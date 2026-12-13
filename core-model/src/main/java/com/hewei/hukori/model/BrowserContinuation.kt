package com.hewei.hukori.model

/** A UI request belongs to one occurrence and one navigation decision. No elapsed-time cutoff. */
class BrowserContinuation {
    data class Request(val occurrence: String, val sequence: Long)
    private var occurrence = ""
    private var sequence = 0L
    private var automatic = false
    private var opened = false
    fun begin(id: String) { occurrence=id;sequence++;automatic=true;opened=false }
    fun leave() { sequence++;automatic=false }
    fun request(automatically: Boolean): Request? {
        if(opened || automatically && !automatic)return null
        automatic=false
        return Request(occurrence,++sequence)
    }
    fun current(request: Request) = !opened && request.occurrence==occurrence && request.sequence==sequence
    fun opened(request: Request): Boolean {
        if(!current(request))return false
        opened=true;automatic=false;sequence++
        return true
    }
}
