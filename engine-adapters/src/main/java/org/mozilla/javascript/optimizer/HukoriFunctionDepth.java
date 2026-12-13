package org.mozilla.javascript.optimizer;

import org.mozilla.javascript.Context;

/** Mirrors the interpreter's configured stack bound for generated function bodies. */
public final class HukoriFunctionDepth {
    private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<>();

    public static void enter(Context cx) {
        int[] depth = DEPTH.get();
        if (depth == null) { depth = new int[1]; DEPTH.set(depth); }
        if (depth[0] >= cx.getMaximumInterpreterStackDepth()) {
            throw Context.reportRuntimeError("Exceeded maximum stack depth");
        }
        depth[0]++;
    }

    public static void exit() {
        int[] depth = DEPTH.get();
        if (depth != null && --depth[0] == 0) DEPTH.remove();
    }
    private HukoriFunctionDepth() {}
}
