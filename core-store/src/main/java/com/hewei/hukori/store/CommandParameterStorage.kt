package com.hewei.hukori.store

/** Fits the 64-character store domain limit even for long or non-ASCII command IDs. */
object CommandParameterStorage {
    const val INITIALIZED="command.parameters.initialized"
    fun domain(owner:String)="command.parameters."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
        java.security.MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8)))
}
