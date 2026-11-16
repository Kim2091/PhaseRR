package dev.kim2091.photondlssrr.irisvk;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.motion.EntityMotion;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.irisshaders.iris.backend.PipelineState;

/**
 * Iris 1.12: logs, once per distinct result, how Iris bound a program's {@code at_prevPos} input when
 * one of its vertex formats has the attribute. A declared input must read the attribute's element (same
 * vertex binding, offset and format), or the pack reads other data; that is a status warning. Programs
 * that do not declare it are not reported.
 */
public final class PrevPosCheck {
    private static final Set<String> LOGGED = new HashSet<>();

    private PrevPosCheck() {
    }

    public static void afterAttributes(List<VertexFormat> formats, List<PipelineState.Attribute> attrs) {
        try {
            if (formats == null || attrs == null) {
                return;
            }
            int binding = -1;
            VertexFormatElement element = null;
            for (int i = 0; i < formats.size(); i++) {
                VertexFormat f = formats.get(i);
                VertexFormatElement e = f == null ? null : f.getElement(EntityMotion.ATTRIBUTE);
                if (e != null) {
                    binding = i;
                    element = e;
                    break;
                }
            }
            if (element == null) {
                return;
            }
            PipelineState.Attribute found = null;
            for (PipelineState.Attribute a : attrs) {
                if (EntityMotion.ATTRIBUTE.equals(a.name())) {
                    found = a;
                    break;
                }
            }
            if (found == null) {
                return;
            }
            boolean ok = found.binding() == binding && found.offset() == element.offset()
                && found.format() == element.format();
            String result = EntityMotion.ATTRIBUTE + " at location " + found.location() + ", binding "
                + found.binding() + ", offset " + found.offset() + ", " + found.format() + " (format: binding "
                + binding + ", offset " + element.offset() + ", " + element.format() + ")";
            if (!LOGGED.add(result)) {
                return;
            }
            RrLog.info("Iris 1.12 vertex inputs: " + result);
            if (!ok) {
                RrStatus.set("Entity motion attribute", "WARNING: " + result);
            } else {
                String current = RrStatus.get("Entity motion attribute");
                if (current == null || !current.startsWith("WARNING")) {
                    RrStatus.setQuiet("Entity motion attribute", "bound: " + result);
                }
            }
        } catch (Throwable t) {
            RrLog.warn("at_prevPos input check failed: " + t);
        }
    }
}
