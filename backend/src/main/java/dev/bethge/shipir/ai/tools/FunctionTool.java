package dev.bethge.shipir.ai.tools;

import dev.bethge.shipir.auth.Role;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * {@link AiTool} backed by a function whose return value is serialised as the result. {@code targetsOf} (optional)
 * resolves what a write call acts on for the Confirm card, see {@link AiTool#targets}.
 */
record FunctionTool(String name, String description, Map<String, Object> parameters, Role requiredRole,
                    boolean write, BiFunction<Map<String, Object>, ToolContext, Object> handler,
                    Function<Object, String> serializer,
                    BiFunction<Map<String, Object>, ToolContext, Map<String, String>> targetsOf) implements AiTool {

    FunctionTool(String name, String description, Map<String, Object> parameters, Role requiredRole, boolean write,
                 BiFunction<Map<String, Object>, ToolContext, Object> handler, Function<Object, String> serializer) {
        this(name, description, parameters, requiredRole, write, handler, serializer, null);
    }

    @Override
    public ToolResult execute(Map<String, Object> args, ToolContext ctx) {
        return ToolResult.ok(serializer.apply(handler.apply(args, ctx)));
    }

    @Override
    public Map<String, String> targets(Map<String, Object> args, ToolContext ctx) {
        return targetsOf == null ? Map.of() : targetsOf.apply(args, ctx);
    }
}
