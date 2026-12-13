# Hukori engine adapters

This source overlay replaces only the listed classes from MVEL 2.6.0.Final
(Apache-2.0) and Rhino 1.9.2 (MPL-2.0). Original package names, copyright
headers and public contracts are retained. The build assembles the original
binaries and the replacement classes into one jar; it never ships duplicate
engine classes.

MVEL changes: nestable optimizer scopes and an optional member invocation
provider. The provider receives resolved metadata and already evaluated
arguments. Each AST node binds its member once, avoiding per-access
thread-local lookup. Local variable declarations no longer allocate an
exception for an absent local; chained and overridden resolver semantics
are preserved. For-loop local scopes store values in invocation-owned
resolvers; outer writes still resolve through the parent. Generating an
invoker never evaluates a user expression. `MathProcessor` adds a guarded
integer arithmetic/comparison path, preserving upstream's different overflow
rules for identical types and primitive/wrapper pairs. Other operations and
operand types use the unchanged upstream implementation. Differential tests
load the original 2.6.0.Final binary in an isolated loader as the oracle.

Rhino changes: allow explicit compiled mode on Android with our DEX loader,
while retaining the interpreter default; emit Java 5 classfiles and direct ScriptRuntime calls instead
of desktop jdk.dynalink call sites. The operations follow Rhino's DefaultLinker.
Generated body wrappers use a child DEX loader when the Android defining
loader cannot implement Rhino's loader interface. Generated function entry/exit accounting preserves the interpreter's depth
limit in compiled scripts. Instruction observers remain enabled.
The optional shared-frozen JS environment uses HukoriScopeSupport to keep
legacy With/Call/Script/Continuation helpers local to each invocation; the
ordinary independent standard-library initialization remains the default.
Function.getDeclarationScope routes only native functions declared in this
explicit shared library to the active call scope, preserving Function/eval
and callback globals. User closures and ordinary scopes retain lexical lookup.

Upstream sources:
- https://github.com/mvel/mvel/tree/mvel2-2.6.0.Final
- https://github.com/mozilla/rhino/tree/Rhino1_9_2_Release

`JavaMembers.java` and `MemberBox.java` retain Rhino 1.9.2's MPL-2.0 headers. The overlay caches reflection/type metadata in a bounded engine-owned cache; mutable JS wrappers and invocation state are still constructed for each execution. Upstream source archive SHA-256: `8b4a49d19fcb5542631c0d961385d6f2dd2fcd7a31b57e9ff8a217d7dacc9dae`.
