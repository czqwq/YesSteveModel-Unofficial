package com.fox.ysmu.api.rendering;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.ysmu;

/**
 * MoreAnimation 1.20.1 compat/ysm/YsmAnimationBridge.java:228-283,453-500.
 * Hosts select clips, start times and protected bones. Apply the action first, then the expression.
 * The draw event owns restoration on 1.7.10, where the geometry is shared across entities.
 */
public final class YsmAnimationBridge {

    private YsmAnimationBridge() {}

    /** Elapsed times are seconds since each independent start. Either clip can be absent. */
    public static void apply(RenderModelEvent event, YsmAnimationClip action, double actionSeconds, boolean loopAction,
        YsmAnimationClip expression, double expressionSeconds) {
        if (action == null && expression == null) return;
        var entity = event.target();
        var bones = event.bones();
        float health = entity.getHealth();
        float maxHealth = entity.getMaxHealth();
        if (action != null) {
            double elapsed = Math.max(0, actionSeconds);
            applyClip(
                bones,
                action,
                loopAction ? elapsed % action.length : Math.min(elapsed, action.length),
                health,
                maxHealth);
        }
        if (expression != null) {
            applyClip(bones, expression, Math.max(0, expressionSeconds) % expression.length, health, maxHealth);
        }
    }

    /**
     * Sample at clip time. A host can supply a filtered map for protected expression bones.
     * A failed sample leaves the preceding pose intact, including previously applied action channels.
     * That clip stays disabled until the host reads fresh clips on resource reload.
     */
    public static boolean applyClip(Map<String, Bone> bones, YsmAnimationClip clip, double seconds, float health,
        float maxHealth) {
        if (clip.invalidSample) return false;
        var samples = new ArrayList<float[]>(clip.channels.size());
        try {
            for (var channel : clip.channels) samples.add(channel.sample(seconds, health, maxHealth));
        } catch (RuntimeException failure) {
            clip.invalidSample = true;
            ysmu.LOG.error("YSM overlay clip {} evaluation failed", clip.name, failure);
            return false;
        }

        Map<String, Bone> normalized = null;
        int index = 0;
        for (var channel : clip.channels) {
            float[] values = samples.get(index++);
            String name = channel.bone();
            Bone bone = bones.get(name);
            if (bone == null && "MRoot".equals(name)) bone = bones.get("MAllBody");
            if (bone == null) {
                if (normalized == null) {
                    normalized = new HashMap<>();
                    for (var entry : bones.entrySet()) {
                        normalized.putIfAbsent(
                            entry.getKey()
                                .toLowerCase(Locale.ROOT),
                            entry.getValue());
                    }
                }
                bone = normalized.get(name.toLowerCase(Locale.ROOT));
            }
            if (bone == null) continue;
            float[] pose = bone.snapshot();
            if (channel.offset() == 0) {
                var bind = bone.bind();
                pose[0] = bind.x - (float) Math.toRadians(values[0]);
                pose[1] = bind.y - (float) Math.toRadians(values[1]);
                pose[2] = bind.z + (float) Math.toRadians(values[2]);
            } else {
                System.arraycopy(values, 0, pose, channel.offset(), 3);
            }
            bone.apply(pose);
        }
        return true;
    }
}
