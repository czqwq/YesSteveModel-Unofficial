package com.fox.ysmu.model.resource.mxc;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationControllerFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawSubEntity;

/** Source declarations that the 1.7 folder bridge must keep on its existing compatibility path. */
public final class MxcManagedSupport {

    private MxcManagedSupport() {}

    /**
     * Inspect a freshly deserialized folder before default animation filtering. Leave actual program,
     * geometry and media validation to the compiler so a normal import performs that work only once.
     */
    public static boolean canCompile(RawYsmModel raw) {
        var player = raw.mainEntity;
        if (player.mainModel == null || player.armModel == null || player.textures.isEmpty()) return false;
        // ModelInfoBuilder.java:164-188. Only a radio with actions may omit its assignment target.
        // MxcModelReader.settings supports these three controls in the current schema.
        for (var button : raw.properties.extraAnimationButtons) {
            for (var form : button.forms) {
                boolean radio = "radio".equals(form.type);
                if (!radio && !"checkbox".equals(form.type) && !"range".equals(form.type)) return false;
                if (form.defaultValue.isBlank() && !(radio && !form.labels.isEmpty())) return false;
            }
        }
        // RawModelAssembler.java:276-283 keys player controllers by file stem. The 1.7 list can
        // contain different files with the same stem, which the MXC map would silently overwrite.
        if (player.animationControllerFiles.size() > 1) {
            var names = new HashSet<String>();
            for (var file : player.animationControllerFiles) {
                if (!names.add(file.name)) return false;
            }
        }
        return programs(player.animationFiles.values(), player.animationControllerFiles)
            && replacements(raw.projectiles.values())
            && replacements(raw.vehicles.values());
    }

    // RawModelAssembler.java:332-377. Each replacement has a single texture set and at most
    // one animation and controller. The adapter binds these by match, independently of the stem.
    private static boolean replacements(Collection<RawSubEntity> targets) {
        for (var target : targets) {
            if (target.model == null || target.matchIds == null
                || target.matchIds.length == 0
                || target.textures.size() != 1
                || target.animationFiles.size() > 1
                || target.animationControllerFiles.size() > 1
                || !programs(target.animationFiles.values(), target.animationControllerFiles)) return false;
        }
        return true;
    }

    private static boolean programs(Collection<RawAnimationFile> animations,
        List<RawAnimationControllerFile> controllers) {
        // AnimationControllerBuilder.java:75-110 carries blend lengths and curves, but no
        // blend_via_shortest_path bit as carried by the 1.7 binary controller.
        for (var file : controllers) {
            for (var controller : file.controllers.values()) {
                for (var state : controller.states) {
                    if (state.blendViaShortestPath) return false;
                }
            }
        }
        // AnimationBuilder.java:43-83 keeps authored names and sound events. Its clip payload
        // cannot distinguish these 1.7 extensions from an otherwise identical default clip.
        for (var file : animations) {
            for (var clip : file.animations.values()) {
                if (clip.animSpeed != null || clip.animTimeUpdate != null || clip.hasParticleEffects) return false;
            }
        }
        return true;
    }
}
