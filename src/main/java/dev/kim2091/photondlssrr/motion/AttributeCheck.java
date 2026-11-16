package dev.kim2091.photondlssrr.motion;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;

import java.util.HashMap;
import java.util.Map;

import org.lwjgl.opengl.GL20;

/**
 * Logs where each linked Iris program whose vertex format has {@link EntityMotion#ATTRIBUTE} got it, next
 * to {@code iris_Entity}, once per program name and result. A program that declares the attribute must
 * have it at the element's index in the format, or the pack reads another attribute's data; that is a
 * status warning. A program that does not declare it ignores it.
 */
public final class AttributeCheck {
    private static final Map<String, String> LOGGED = new HashMap<>();

    private AttributeCheck() {
    }

    public static void afterLink(String name, String vertexSource, VertexFormat format, int program) {
        VertexFormatElement element = format == null ? null : format.getElement(EntityMotion.ATTRIBUTE);
        if (element == null) {
            return;
        }
        int index = format.getElements().indexOf(element);
        int location = GL20.glGetAttribLocation(program, EntityMotion.ATTRIBUTE);
        int entity = GL20.glGetAttribLocation(program, "iris_Entity");
        boolean declared = vertexSource != null && vertexSource.contains(EntityMotion.ATTRIBUTE);
        String result = name + ": " + EntityMotion.ATTRIBUTE + " at " + location + " (format index " + index
            + "), iris_Entity at " + entity + (declared ? "" : "; not declared by the pack");
        if (result.equals(LOGGED.put(name, result))) {
            return;
        }
        RrLog.info(result);
        if (declared && location != index) {
            RrStatus.set("Entity motion attribute", "WARNING: " + result);
        } else if (declared) {
            String current = RrStatus.get("Entity motion attribute");
            if (current == null || !current.startsWith("WARNING")) {
                RrStatus.setQuiet("Entity motion attribute", "bound at " + location + " in " + name);
            }
        }
    }
}
