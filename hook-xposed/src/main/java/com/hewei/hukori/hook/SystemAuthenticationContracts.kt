package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery

/** Sample-backed layouts, selected by complete contracts rather than Android versions. */
internal object SystemAuthenticationContracts {
    const val authenticationRepository = "com.android.systemui.authentication.data.repository.AuthenticationRepositoryImpl"
    val scene = SystemMethodQuery("authentication.scene/3", "$authenticationRepository\$checkCredential", "invokeSuspend", "java.lang.Object",
        listOf(listOf("java.lang.Object")), nestedClass = true)
    val keyguardLayouts = listOf(
        listOf("int", "boolean", "int"),
        listOf("int", "int", "boolean"),
        listOf("int", "boolean", "int", "int"),
        listOf("int", "java.time.Duration", "boolean", "boolean"),
        listOf("int", "boolean", "java.time.Duration", "boolean"),
    )
    data class KeyguardLayout(val success: Int, val lockout: Int)
    fun layout(parameters: List<String>): KeyguardLayout {
        require(parameters in keyguardLayouts)
        return if (parameters[1] == "boolean") KeyguardLayout(1, 2) else KeyguardLayout(2, 1)
    }
    fun keyguard(owner: String) = SystemMethodQuery("authentication.keyguard/$owner/2", owner,
        "reportUnlockAttempt", "void", keyguardLayouts, nestedClass = true,
        invokes = listOf(SystemMethodDescriptor("com.android.internal.widget.LockPatternUtils",
            "reportSuccessfulPasswordAttempt", listOf("int"), "void")))

    data class CredentialEntry(val method: SystemMethodDescriptor, val user: Int, val quality: Int? = null)
    private const val service = "com.android.server.locksettings.LockSettingsService"
    private const val credential = "com.android.internal.widget.LockscreenCredential"
    val credentialEntries = listOf(
        CredentialEntry(SystemMethodDescriptor(service, "setLockCredential", listOf("byte[]", "int", "byte[]", "int", "int", "boolean"), "void"), 4, 3),
        CredentialEntry(SystemMethodDescriptor(service, "setLockCredentialWithToken", listOf("byte[]", "int", "long", "byte[]", "int", "int"), "boolean"), 5, 4),
        CredentialEntry(SystemMethodDescriptor(service, "setLockCredential", listOf(credential, credential, "int"), "boolean"), 2),
        CredentialEntry(SystemMethodDescriptor(service, "setLockCredentialWithToken", listOf(credential, "long", "byte[]", "int"), "boolean"), 3),
    )
}
