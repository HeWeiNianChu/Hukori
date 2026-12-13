package org.mvel2.integration.impl;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import org.mvel2.integration.VariableResolver;
import org.mvel2.integration.VariableResolverFactory;

/** Invocation-local for-loop scope. Values live in resolvers, avoiding a map lookup
 * for every loop-counter read/write. Assignments to outer variables still resolve
 * through the parent, and each loop invocation owns a fresh scope. */
public final class HukoriLoopResolverFactory extends CachingMapVariableResolverFactory {
    public HukoriLoopResolverFactory(VariableResolverFactory parent) {
        super(new HashMap<String, Object>(1));
        setNextFactory(parent);
    }
    private static final class LocalValue extends SimpleSTValueResolver {
        private final String name;
        LocalValue(String name, Object value, Class<?> type) { super(value, type); this.name = name; }
        @Override public String getName() { return name; }
        @Override public int getFlags() { return 0; }
    }
    @Override protected VariableResolver newValueResolver(String name, Object value, Class<?> type) {
        return new LocalValue(name, value, type);
    }
    @Override public Set<String> getKnownVariables() {
        Set<String> names = new HashSet<>(variables.keySet());
        names.addAll(variableResolvers.keySet());
        if (nextFactory != null) names.addAll(nextFactory.getKnownVariables());
        return names;
    }
}
