package com.hewei.hukori.runtime
import com.hewei.hukori.model.HookSpec
import java.lang.reflect.Method

fun interface HookResolver { fun resolve(spec: HookSpec, loader: ClassLoader): Method }
class ExactHookResolver : HookResolver {
    override fun resolve(spec: HookSpec, loader: ClassLoader): Method {
        val cls = Class.forName(spec.className, false, loader)
        return resolveClass(spec,cls)
    }
    fun resolveClass(spec:HookSpec,cls:Class<*>):Method {
        require(cls.name==spec.className){"loader_class_mismatch"}
        fun matches(type: Class<*>, expected: String) = type.name == expected || type.typeName == expected
        fun matching(method:Method)=
            method.name == spec.methodName && method.parameterTypes.size == spec.parameterTypes.size &&
                method.parameterTypes.zip(spec.parameterTypes).all { (type, expected) -> matches(type, expected) } &&
                matches(method.returnType, spec.returnType)
        var current:Class<*>?=cls
        var candidates=emptyList<Method>()
        while(current!=null && candidates.isEmpty()){candidates=current.declaredMethods.filter(::matching);current=current.superclass}
        if(candidates.isEmpty())candidates=cls.methods.filter{it.declaringClass.isInterface&&!java.lang.reflect.Modifier.isAbstract(it.modifiers)&&matching(it)}.distinct()
        check(candidates.size == 1) { if (candidates.isEmpty()) "method_not_found：未找到完整签名" else "ambiguous_method：签名存在多个候选" }
        return AndroidVirtualMethod.resolve(cls,candidates.single())
    }
}
