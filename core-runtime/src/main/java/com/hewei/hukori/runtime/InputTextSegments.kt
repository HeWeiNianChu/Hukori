package com.hewei.hukori.runtime

import com.hewei.hukori.model.InputTextChunks

/** Android ICU regex and JVM regex both implement extended grapheme clusters (\X). */
object InputTextSegments {
    private val grapheme=Regex("\\X")
    fun split(text:String,mode:InputTextChunks,size:Int):List<String>{
        require(size>0)
        if(mode==InputTextChunks.ALL || text.isEmpty())return listOf(text)
        if(mode==InputTextChunks.LINE){
            val parts=ArrayList<String>();var from=0
            text.forEachIndexed {i,c->if(c=='\n'){parts+=text.substring(from,i+1);from=i+1}}
            if(from<text.length)parts+=text.substring(from)
            return parts
        }
        val result=ArrayList<String>();val chunk=StringBuilder();var count=0
        grapheme.findAll(text).forEach {match->chunk.append(match.value);count++
            if(count==if(mode==InputTextChunks.GRAPHEME)1 else size){result+=chunk.toString();chunk.setLength(0);count=0}}
        if(chunk.isNotEmpty())result+=chunk.toString()
        return result
    }
}
