package com.fox.ysmu.client.render;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;

import com.fox.ysmu.Config;

/** World-frame decisions from client/entity/PhysicsLodScheduler.java:25-123,155-211. */
final class PhysicsLodScheduler {

    enum Mode {
        FULL,
        REUSE_ONLY,
        SUSPENDED
    }

    record Settings(boolean enabled, double maxDistance, double reducedRateDistance, int maxActivePlayers,
        int offscreenGraceTicks) {

        static Settings current() {
            return new Settings(
                Config.PHYSICS_ENABLED,
                Config.PHYSICS_MAX_DISTANCE,
                Config.PHYSICS_REDUCED_RATE_DISTANCE,
                Config.PHYSICS_MAX_ACTIVE_PLAYERS,
                Config.PHYSICS_OFFSCREEN_GRACE_TICKS);
        }
    }

    record Candidate(int entityId, boolean exempt, double distanceSq, boolean behindCamera) {}

    /**
     * 1.7 ActiveRenderInfo already reads the view after orientCamera has collision-clipped the third-person arm.
     * RenderGlobal.java:458-482 translates world positions by the interpolated view entity's render origin.
     */
    record Camera(double x, double y, double z, double lookX, double lookY, double lookZ) {

        static Camera fromView(FloatBuffer modelView, double originX, double originY, double originZ) {
            // Invert the view only. ActiveRenderInfo.objectX/Y/Z are on the projection near plane.
            var inverse = new Matrix4f().set(0, modelView)
                .invertAffine();
            double lx = -inverse.m20(), ly = -inverse.m21(), lz = -inverse.m22();
            double length = Math.sqrt(lx * lx + ly * ly + lz * lz);
            double x = originX + inverse.m30(), y = originY + inverse.m31(), z = originZ + inverse.m32();
            if (!(length > 0) || !Double.isFinite(length)
                || !Double.isFinite(x)
                || !Double.isFinite(y)
                || !Double.isFinite(z)) return null;
            return new Camera(x, y, z, lx / length, ly / length, lz / length);
        }

        Candidate candidate(int id, boolean exempt, double centerX, double centerY, double centerZ) {
            double dx = centerX - x, dy = centerY - y, dz = centerZ - z;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            boolean behind = !exempt && distanceSq > 36
                && (dx * lookX + dy * lookY + dz * lookZ) / Math.sqrt(distanceSq) < -0.25;
            return new Candidate(id, exempt, distanceSq, behind);
        }
    }

    private Map<Integer, Double> behindSince = new HashMap<>();
    private Map<Integer, Double> nextBehind = new HashMap<>();
    private final List<Integer> eligible = new ArrayList<>();

    void evaluate(List<Candidate> candidates, Settings settings, long frame, double ticks, List<Mode> result) {
        result.clear();
        eligible.clear();
        nextBehind.clear();
        double maximum = settings.maxDistance * settings.maxDistance;
        double reduced = settings.reducedRateDistance * settings.reducedRateDistance;
        for (int i = 0; i < candidates.size(); i++) {
            var candidate = candidates.get(i);
            result.add(Mode.SUSPENDED);
            if (!settings.enabled) continue;
            if (candidate.exempt) {
                result.set(i, Mode.FULL);
                continue;
            }
            if (candidate.distanceSq > maximum) continue;
            if (candidate.behindCamera) {
                double first = behindSince.getOrDefault(candidate.entityId, ticks);
                nextBehind.put(candidate.entityId, first);
                if (ticks - first >= settings.offscreenGraceTicks) continue;
            }
            eligible.add(i);
        }
        var previous = behindSince;
        behindSince = nextBehind;
        nextBehind = previous;
        if (settings.maxActivePlayers <= 0) return;
        // List.sort is stable, retaining registration order at equal distances.
        if (eligible.size() > settings.maxActivePlayers)
            eligible.sort(Comparator.comparingDouble(index -> candidates.get(index).distanceSq));
        int limit = Math.min(settings.maxActivePlayers, eligible.size());
        for (int rank = 0; rank < limit; rank++) {
            int index = eligible.get(rank);
            var candidate = candidates.get(index);
            boolean full = candidate.distanceSq <= reduced || ((frame + candidate.entityId) & 1L) == 0L;
            result.set(index, full ? Mode.FULL : Mode.REUSE_ONLY);
        }
    }

    void clear() {
        behindSince.clear();
        nextBehind.clear();
        eligible.clear();
    }
}
