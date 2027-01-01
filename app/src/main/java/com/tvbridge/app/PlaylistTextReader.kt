package com.tvbridge.app

import java.io.Reader

internal object PlaylistTextReader {
    private val hlsTags = listOf("#EXT-X-TARGETDURATION", "#EXT-X-STREAM-INF", "#EXT-X-MEDIA-SEQUENCE", "#EXT-X-I-FRAME-STREAM-INF", "#EXT-X-PART", "#EXT-X-ENDLIST")
    private fun utf8Length(s: CharSequence): Int {
        var total = 0
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i].code
            total += when {
                c < 0x80 -> 1
                c < 0x800 -> 2
                c in 0xD800..0xDBFF && i + 1 < len -> { i++; 4 }
                else -> 3
            }
            i++
        }
        return total
    }

    private val txtRow=Regex("""^[^,\r\n]{0,160},\s*"?(?:https?://|rtsp://|udp://|#genre#)""",RegexOption.IGNORE_CASE)
    fun parse(input:Reader,scope:String,baseUrl:String?,previous:((String)->LiveChannel?)?=null):List<LiveChannel>{
        val reader=input.buffered()
        reader.mark(4096)
        val probe=StringBuilder()
        var first=reader.read();var skipped=0
        while(first>=0&&(first.toChar().isWhitespace()||first==0xfeff)&&skipped++<1024)first=reader.read()
        if(first>=0){
            probe.append(first.toChar())
            while(probe.length<256){val c=reader.read();if(c<0)break;probe.append(c.toChar())}
        }
        reader.reset()
        val head=probe.toString().trim()
        val afterBracket=if(head.startsWith("["))head.drop(1).firstOrNull{!it.isWhitespace()} else null
        val isStructured=head.startsWith("{")||head.startsWith("<")||head.startsWith("[playlist]",true)||
            afterBracket==null&&head.startsWith("[")||afterBracket=='{'||afterBracket=='"'||afterBracket=='['||afterBracket==']'
        val channels=PlaylistParser.Channels(scope,baseUrl,previous)
        if(isStructured&&!txtRow.containsMatchIn(head)){
            val text=StringBuilder();val buffer=CharArray(8192)
            while(true){val n=reader.read(buffer);if(n<0)break;require(text.length+n<=2*1024*1024){"JSON / XML / PLS 节目单最大 2 MB，请改用 M3U 或 TXT"};text.append(buffer,0,n)}
            val raw=text.toString().removePrefix("\uFEFF").trim()
            try{
                PlaylistParser.structured(raw,channels)
            }catch(e:Exception){
                if(e is PlaylistParser.LimitExceeded||raw.contains("<!DOCTYPE",true)||raw.contains("<!ENTITY",true)||raw.lineSequence().none{txtRow.containsMatchIn(it.trim())})throw e
                return plain(raw.reader(),PlaylistParser.Channels(scope,baseUrl,previous))
            }
            val parsed=channels.result()
            return parsed.ifEmpty{plain(raw.reader(),channels)}
        }
        return plain(reader,channels)
    }
    private fun plain(reader:Reader,channels:PlaylistParser.Channels):List<LiveChannel>{
        var bytes=0
        var group="未分组"
        fun row(value:String){
            val comma=value.indexOf(',')
            if(comma<0)return
            val name=value.substring(0,comma).trim().trim('"')
            val location=value.substring(comma+1).trim().trim('"')
            if(location=="#genre#")group=name.removeSurrounding("[","]").trim()
            else channels.add(name,group,PlaylistParser.routes(location))
        }
        val line=StringBuilder()
        while(true){
            line.setLength(0)
            var eof=false
            while(true){
                val c=reader.read()
                if(c<0){eof=true;break}
                if(c==10)break
                if(c==13){reader.mark(1);if(reader.read()!=10)reader.reset();break}
                require(line.length<256*1024){"节目单单行过长"}
                line.append(c.toChar())
            }
            if(line.isEmpty()&&eof)break
            bytes+=utf8Length(line)+1
            require(bytes<=PlaylistParser.MAX_BYTES){"节目单超过 20 MB"}
            val value=line.toString().removePrefix("\uFEFF").trim()
            require(!hlsTags.any { value == it || value.startsWith("$it:") }){"这是视频流清单，请使用在线地址添加为直播直链。"}
            if(channels.inEntry&&!value.startsWith("#")&&value.isNotEmpty()&&
                (txtRow.containsMatchIn(value)||
                    value.length>2&&value.startsWith("[")&&value.endsWith("]")&&!value.contains(',')||
                    value.startsWith("[")&&value.indexOf(']')>1&&value.substring(value.indexOf(']')+1).trim().removePrefix(",").trim().let{it.contains(',')&&!it.substringBefore(',').contains("://")}))
                channels.endEntry()
            when{
                value.startsWith("#EXTINF:")->channels.entry(value)
                value.startsWith("#EXTVLCOPT:")&&channels.inEntry->channels.option(value)
                value.startsWith("#")||value.isEmpty()->Unit
                channels.inEntry->channels.route(value)
                value.length>2&&value.startsWith("[")&&value.endsWith("]")&&!value.contains(',')->group=value.substring(1,value.length-1).trim()
                value.startsWith("[")&&value.indexOf(']')>1&&value.substring(value.indexOf(']')+1).trim().removePrefix(",").trim().let{it.contains(',')&&!it.substringBefore(',').contains("://")}->{val close=value.indexOf(']');group=value.substring(1,close).trim();row(value.substring(close+1).trim().removePrefix(",").trim())}
                else->row(value)
            }
        }
        return channels.result()
    }
}
