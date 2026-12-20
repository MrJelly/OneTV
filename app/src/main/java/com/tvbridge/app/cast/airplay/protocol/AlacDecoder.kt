package com.tvbridge.app.cast.airplay.protocol

class AlacDecoder(
    private val frameLength: Int,
    private val bitDepth: Int,
    private val riceHistoryMultiplier: Int,
    private val riceInitialHistory: Int,
    private val riceLimit: Int,
    private val channels: Int
) {
    private val predictor: IntArray
    private val mixBufferU: IntArray
    private val mixBufferV: IntArray
    private val coefficientsU = ShortArray(32)
    private val coefficientsV = ShortArray(32)

    private var data: ByteArray = ByteArray(0)
    private var bitPosition: Int = 0
    private var bitLimit: Int = 0

    init {
        if (bitDepth != 16) {
            throw IllegalArgumentException("Only 16-bit ALAC is supported")
        }
        predictor = IntArray(frameLength)
        mixBufferU = IntArray(frameLength)
        mixBufferV = IntArray(frameLength)
    }

    fun maximumOutputSamples(): Int {
        return frameLength * channels
    }

    fun decode(input: ByteArray, offset: Int, length: Int, output: ShortArray): Int {
        data = ByteArray(length + 8)
        System.arraycopy(input, offset, data, 0, length)
        bitPosition = 0
        bitLimit = length * 8

        var channelIndex = 0
        var frames = frameLength
        while (bitPosition + 3 <= bitLimit) {
            val tag = readBits(3)
            when (tag) {
                ID_SCE, ID_LFE -> {
                    frames = decodeSingleChannel(output, channelIndex)
                    channelIndex += 1
                }
                ID_CPE -> {
                    if (channelIndex + 2 > channels) {
                        throw IllegalStateException("Channel pair exceeds configured channels")
                    }
                    frames = decodeChannelPair(output, channelIndex)
                    channelIndex += 2
                }
                ID_DSE -> {
                    readBits(4)
                    val byteAlign = readBits(1) != 0
                    var count = readBits(8)
                    if (count == 255) count += readBits(8)
                    if (byteAlign) alignToByte()
                    bitPosition += count * 8
                }
                ID_FIL -> {
                    var count = readBits(4)
                    if (count == 15) count += readBits(8) - 1
                    bitPosition += count * 8
                }
                ID_END -> {
                    alignToByte()
                    return frames
                }
                ID_CCE, ID_PCE -> throw IllegalStateException("Unsupported ALAC element $tag")
                else -> throw IllegalStateException("Unsupported ALAC element $tag")
            }
            if (channelIndex >= channels) {
                return frames
            }
        }
        return frames
    }

    private fun decodeSingleChannel(output: ShortArray, channelIndex: Int): Int {
        readBits(4)
        readBits(12)
        val header = readBits(4)
        val partialFrame = (header shr 3) != 0
        val bytesShifted = (header shr 1) and 3
        val escape = (header and 1) != 0
        val channelBits = bitDepth - bytesShifted * 8
        var samples = frameLength
        if (partialFrame) {
            samples = (readBits(16) shl 16) or readBits(16)
            checkSamples(samples)
        }
        if (!escape) {
            readBits(8)
            readBits(8)
            val modeByte = readBits(8)
            val mode = modeByte shr 4
            val denominatorShift = modeByte and 0x0F
            val factorByte = readBits(8)
            val predictorFactor = factorByte shr 5
            val coefficientCount = factorByte and 0x1F
            for (i in 0 until coefficientCount) {
                coefficientsU[i] = readBits(16).toShort()
            }
            if (bytesShifted != 0) {
                bitPosition += bytesShifted * 8 * samples
            }
            decodeResiduals(predictor, samples, channelBits, riceHistoryMultiplier * predictorFactor / 4)
            reconstruct(mode, predictor, mixBufferU, samples, coefficientsU, coefficientCount, channelBits, denominatorShift)
        } else {
            val shift = 32 - bitDepth
            for (i in 0 until samples) {
                mixBufferU[i] = (readBits(bitDepth) shl shift) shr shift
            }
        }
        for (i in 0 until samples) {
            output[i * channels + channelIndex] = mixBufferU[i].toShort()
        }
        return samples
    }

    private fun decodeChannelPair(output: ShortArray, channelIndex: Int): Int {
        readBits(4)
        readBits(12)
        val header = readBits(4)
        val partialFrame = (header shr 3) != 0
        val bytesShifted = (header shr 1) and 3
        val escape = (header and 1) != 0
        val channelBits = bitDepth - bytesShifted * 8 + 1
        var samples = frameLength
        if (partialFrame) {
            samples = (readBits(16) shl 16) or readBits(16)
            checkSamples(samples)
        }
        var mixBits = 0
        var mixResidue = 0
        if (!escape) {
            mixBits = readBits(8)
            mixResidue = readBits(8).toByte().toInt()

            var modeByte = readBits(8)
            val modeU = modeByte shr 4
            val denominatorShiftU = modeByte and 0x0F
            var factorByte = readBits(8)
            val predictorFactorU = factorByte shr 5
            val coefficientCountU = factorByte and 0x1F
            for (i in 0 until coefficientCountU) {
                coefficientsU[i] = readBits(16).toShort()
            }

            modeByte = readBits(8)
            val modeV = modeByte shr 4
            val denominatorShiftV = modeByte and 0x0F
            factorByte = readBits(8)
            val predictorFactorV = factorByte shr 5
            val coefficientCountV = factorByte and 0x1F
            for (i in 0 until coefficientCountV) {
                coefficientsV[i] = readBits(16).toShort()
            }

            if (bytesShifted != 0) {
                bitPosition += bytesShifted * 8 * 2 * samples
            }
            decodeResiduals(predictor, samples, channelBits, riceHistoryMultiplier * predictorFactorU / 4)
            reconstruct(modeU, predictor, mixBufferU, samples, coefficientsU, coefficientCountU, channelBits, denominatorShiftU)
            decodeResiduals(predictor, samples, channelBits, riceHistoryMultiplier * predictorFactorV / 4)
            reconstruct(modeV, predictor, mixBufferV, samples, coefficientsV, coefficientCountV, channelBits, denominatorShiftV)
        } else {
            val shift = 32 - bitDepth
            for (i in 0 until samples) {
                mixBufferU[i] = (readBits(bitDepth) shl shift) shr shift
                mixBufferV[i] = (readBits(bitDepth) shl shift) shr shift
            }
        }

        if (mixResidue != 0) {
            for (i in 0 until samples) {
                val left = mixBufferU[i] + mixBufferV[i] - ((mixResidue * mixBufferV[i]) shr mixBits)
                val right = left - mixBufferV[i]
                output[i * channels + channelIndex] = left.toShort()
                output[i * channels + channelIndex + 1] = right.toShort()
            }
        } else {
            for (i in 0 until samples) {
                output[i * channels + channelIndex] = mixBufferU[i].toShort()
                output[i * channels + channelIndex + 1] = mixBufferV[i].toShort()
            }
        }
        return samples
    }

    private fun checkSamples(samples: Int) {
        if (samples < 0 || samples > frameLength) {
            throw IllegalStateException("Partial frame of $samples samples exceeds $frameLength")
        }
    }

    private fun reconstruct(
        mode: Int,
        residuals: IntArray,
        output: IntArray,
        samples: Int,
        coefficients: ShortArray,
        coefficientCount: Int,
        channelBits: Int,
        denominatorShift: Int
    ) {
        if (mode == 0) {
            predict(residuals, output, samples, coefficients, coefficientCount, channelBits, denominatorShift)
        } else {
            predict(residuals, residuals, samples, null, 31, channelBits, 0)
            predict(residuals, output, samples, coefficients, coefficientCount, channelBits, denominatorShift)
        }
    }

    private fun decodeResiduals(output: IntArray, samples: Int, maximumBits: Int, historyMultiplier: Int) {
        var mean = riceInitialHistory
        val limitMask = (1 shl riceLimit) - 1
        var zeroMode = 0
        var count = 0
        while (count < samples) {
            if (bitPosition >= bitLimit) {
                throw IllegalStateException("ALAC residuals run past the packet")
            }
            val m = mean ushr QBSHIFT
            var k = 31 - Integer.numberOfLeadingZeros(m + 3)
            k = Math.min(k, riceLimit)
            val divisor = (1 shl k) - 1

            val value = readRiceValue(divisor, k, maximumBits)
            val decoded = value + zeroMode
            val sign = -(decoded and 1) or 1
            output[count++] = ((decoded + 1) ushr 1) * sign

            mean = historyMultiplier * (value + zeroMode) + mean - ((historyMultiplier * mean) shr QBSHIFT)
            if (value > MAXIMUM_MEAN) {
                mean = MAXIMUM_MEAN
            }
            zeroMode = 0

            if ((mean shl MMULSHIFT) < QB && count < samples) {
                zeroMode = 1
                val runK = Integer.numberOfLeadingZeros(mean) - BITOFF + ((mean + MOFF) shr MDENSHIFT)
                val runDivisor = ((1 shl runK) - 1) and limitMask
                val run = readRunLength(runDivisor, runK)
                if (count + run > samples) {
                    throw IllegalStateException("ALAC zero run exceeds frame")
                }
                for (j in 0 until run) {
                    output[count++] = 0
                }
                if (run >= 65535) {
                    zeroMode = 0
                }
                mean = 0
            }
        }
    }

    private fun readRiceValue(m: Int, k: Int, maximumBits: Int): Int {
        val prefix = countLeadingOnes()
        if (prefix >= MAX_PREFIX) {
            bitPosition += MAX_PREFIX
            return readBits(maximumBits)
        }
        bitPosition += prefix + 1
        if (k == 1) {
            return prefix
        }
        val value = peekBits(k)
        var result = prefix * m
        bitPosition += k - 1
        if (value >= 2) {
            result += value - 1
            bitPosition += 1
        }
        return result
    }

    private fun readRunLength(m: Int, k: Int): Int {
        val prefix = countLeadingOnes()
        if (prefix >= MAX_PREFIX) {
            bitPosition += MAX_PREFIX
            return readBits(MAX_RUN_BITS)
        }
        bitPosition += prefix + 1
        val value = peekBits(k)
        bitPosition += k
        var result = prefix * m + value - 1
        if (value < 2) {
            result -= value - 1
            bitPosition -= 1
        }
        return result
    }

    private fun countLeadingOnes(): Int {
        var count = 0
        var position = bitPosition
        while (count < MAX_PREFIX && ((data[position shr 3].toInt() shr (7 - (position and 7))) and 1) == 1) {
            count++
            position++
        }
        return count
    }

    private fun peekBits(count: Int): Int {
        if (count == 0) {
            return 0
        }
        val byteIndex = bitPosition shr 3
        val window = ((data[byteIndex].toLong() and 0xFFL) shl 32) or
            ((data[byteIndex + 1].toLong() and 0xFFL) shl 24) or
            ((data[byteIndex + 2].toLong() and 0xFFL) shl 16) or
            ((data[byteIndex + 3].toLong() and 0xFFL) shl 8) or
            (data[byteIndex + 4].toLong() and 0xFFL)
        val shift = 40 - (bitPosition and 7) - count
        return ((window ushr shift) and ((1L shl count) - 1L)).toInt()
    }

    private fun readBits(count: Int): Int {
        if (bitPosition + count > bitLimit + 32) {
            throw IllegalStateException("ALAC packet truncated")
        }
        val value = peekBits(count)
        bitPosition += count
        return value
    }

    private fun alignToByte() {
        bitPosition = (bitPosition + 7) and 7.inv()
    }

    companion object {
        private const val ID_SCE = 0
        private const val ID_CPE = 1
        private const val ID_CCE = 2
        private const val ID_LFE = 3
        private const val ID_DSE = 4
        private const val ID_PCE = 5
        private const val ID_FIL = 6
        private const val ID_END = 7

        private const val QBSHIFT = 9
        private const val QB = 1 shl QBSHIFT
        private const val MMULSHIFT = 2
        private const val MDENSHIFT = QBSHIFT - MMULSHIFT - 1
        private const val MOFF = 1 shl (MDENSHIFT - 2)
        private const val BITOFF = 24
        private const val MAX_PREFIX = 9
        private const val MAX_RUN_BITS = 16
        private const val MAXIMUM_MEAN = 0xFFFF

        fun forAirPlay(samplesPerFrame: Int): AlacDecoder {
            return AlacDecoder(if (samplesPerFrame > 0) samplesPerFrame else 352, 16, 40, 10, 14, 2)
        }

        private fun predict(
            residuals: IntArray,
            output: IntArray,
            samples: Int,
            coefficients: ShortArray?,
            activeCount: Int,
            channelBits: Int,
            denominatorShift: Int
        ) {
            val channelShift = 32 - channelBits
            val denominatorHalf = if (denominatorShift > 0) 1 shl (denominatorShift - 1) else 0
            if (samples == 0) {
                return
            }
            output[0] = residuals[0]
            if (activeCount == 0) {
                if (samples > 1 && residuals !== output) {
                    System.arraycopy(residuals, 1, output, 1, samples - 1)
                }
                return
            }
            if (activeCount == 31) {
                var previous = output[0]
                for (j in 1 until samples) {
                    val delta = residuals[j] + previous
                    previous = (delta shl channelShift) shr channelShift
                    output[j] = previous
                }
                return
            }

            var j = 1
            while (j <= activeCount && j < samples) {
                val delta = residuals[j] + output[j - 1]
                output[j] = (delta shl channelShift) shr channelShift
                j++
            }

            val coeffs = coefficients!!
            val limit = activeCount + 1
            for (index in limit until samples) {
                var sum = 0
                val last = index - 1
                val top = output[index - limit]
                for (k in 0 until activeCount) {
                    sum += coeffs[k] * (output[last - k] - top)
                }
                var delta = residuals[index]
                var originalDelta = delta
                val sign = signum(delta)
                delta += top + ((sum + denominatorHalf) shr denominatorShift)
                output[index] = (delta shl channelShift) shr channelShift

                if (sign > 0) {
                    for (k in activeCount - 1 downTo 0) {
                        val difference = top - output[last - k]
                        val differenceSign = signum(difference)
                        coeffs[k] = (coeffs[k] - differenceSign).toShort()
                        originalDelta -= (activeCount - k) * ((differenceSign * difference) shr denominatorShift)
                        if (originalDelta <= 0) {
                            break
                        }
                    }
                } else if (sign < 0) {
                    for (k in activeCount - 1 downTo 0) {
                        val difference = top - output[last - k]
                        val differenceSign = signum(difference)
                        coeffs[k] = (coeffs[k] + differenceSign).toShort()
                        originalDelta -= (activeCount - k) * ((-differenceSign * difference) shr denominatorShift)
                        if (originalDelta >= 0) {
                            break
                        }
                    }
                }
            }
        }

        private fun signum(value: Int): Int {
            return (if (value > 0) 1 else 0) - (if (value < 0) 1 else 0)
        }
    }
}
