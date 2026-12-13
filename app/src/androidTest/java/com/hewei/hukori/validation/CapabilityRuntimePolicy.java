package com.hewei.hukori.validation;

/** Test-only, exact retained-generation boundary; never changes runtime admission or state. */
final class CapabilityRuntimePolicy {
    static final String DEFERRED_EDITOR = "retained-editor-deferred-peer-v1";
    static boolean accepts(String policy, String scope, String mode, String managerApk,
            String loadedApk, long expectedGeneration, long observedGeneration, String state, String reason) {
        if (policy == null || policy.isEmpty()) return "RUNNING".equals(state);
        return DEFERRED_EDITOR.equals(policy) && "owned-editor-v1".equals(scope) && "text".equals(mode)
            && managerApk != null && managerApk.matches("[0-9a-f]{64}")
            && loadedApk != null && loadedApk.matches("[0-9a-f]{64}") && !managerApk.equals(loadedApk)
            && expectedGeneration > 0 && expectedGeneration == observedGeneration
            && "DEFERRED".equals(state) && "peer_retirement_refused".equals(reason);
    }
    private CapabilityRuntimePolicy() {}
}
