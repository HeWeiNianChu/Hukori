/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */
package org.mozilla.javascript;

/** Rhino 1.9.2's public function contract with optional shared-library scope routing. */
public interface Function extends Scriptable, Callable, Constructable {
    @Override Object call(Context cx, Scriptable scope, Scriptable thisObj, Object[] args);
    @Override Scriptable construct(Context cx, Scriptable scope, Object[] args);

    default Scriptable getDeclarationScope() {
        Scriptable scope = getParentScope();
        // User closures and the default, fully independent library retain their lexical scope.
        // Only our explicitly shared native functions use the active invocation's global.
        return scope instanceof HukoriScopeSupport.SharedLibrary
                ? ((HukoriScopeSupport.SharedLibrary) scope).executionScope() : scope;
    }
}
