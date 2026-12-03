package com.tvbridge.app

import java.io.Reader

internal object PlaylistTextReader {
    private val hlsTags = listOf("#EXT-X-TARGETDURATION", "#EXT-X-STREAM-INF", "#EXT-X-MEDIA-SEQUENCE", "#EXT-X-I-FRAME-STREAM-INF", "#EXT-X-PART", "#EXT-X-ENDLIST")
    fun parse(input:Reader,scope:String,baseUrl:String?):List<LiveChannel>{
        val reader=input.buffered()
        reader.mark(4096)
        var first=reader.read();var skipped=0
        while(first>=0&&(first.toChar().isWhitespace()||first==0xfeff)&&skipped++<1024)first=reader.read()
        reader.reset()
        if(first.toChar() in charArrayOf('{','[','<')){
            val text=StringBuilder();val buffer=CharArray(8192)
            while(true){val n=reader.read(buffer);if(n<0)break;require(text.length+n<=2*1024*1024){"JSON / XML / PLS 节目单最大 2 MB，请改用 M3U 或 TXT"};text.append(buffer,0,n)}
            return PlaylistParser.parse(text.toString(),scope,baseUrl)
        }
        val channels=linkedMapOf<String,LiveChannel>()
        var bytes=0;var header="";var options="";var group="未分组"
        fun merge(block:String){
            PlaylistParser.parse(block,scope,baseUrl).forEach{channel->
                val old=channels[channel.id]
                if(old!=null)channels[channel.id]=old.copy(streams=(old.streams+channel.streams).distinct().take(100))
                else if(channels.size<PlaylistParser.MAX_CHANNELS)channels[channel.id]=channel
            }
        }
        while(true){
            val line=StringBuilder()
            var eof=false
            while(true){val c=reader.read();if(c<0){eof=true;break};if(c==10)break;require(line.length<256*1024){"节目单单行过长"};line.append(c.toChar())}
            if(line.isEmpty()&&eof)break
            val raw=line.toString();bytes+=raw.toByteArray(Charsets.UTF_8).size+1
            require(bytes<=PlaylistParser.MAX_BYTES){"节目单超过 20 MB"}
            val value=raw.removePrefix("\uFEFF").trim()
            require(!hlsTags.any { value == it || value.startsWith("$it:") }){"这是视频流清单，请使用在线地址添加为直播直链。"}
            when{
                value.startsWith("#EXTINF:")->{header=value;options=""}
                value.startsWith("#EXTVLCOPT:")->{if(header.isNotEmpty())options+="\n$value"}
                value.startsWith("#")||value.isEmpty()->Unit
                header.isNotEmpty()->{merge("#EXTM3U\n$header$options\n$value");header="";options=""}
                value.substringAfter(',',"").trim().trim('"')=="#genre#"->group=value.substringBefore(',').trim().trim('"')
                else->merge("$group,#genre#\n$value")
            }
        }
        return channels.values.toList()
    }
}
