package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.fox.ysmu.api.molang.MolangNames;
import com.fox.ysmu.client.animation.molang.MolangEventCatalog;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.expression.frontend.MolangFrontendException;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationController;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawKeyframe;

import dev.semaweave.program.ProgramNode;

/** RoamingFieldsClosure.java:15-41,66-77. Only the player's MAIN definition declares persistent fields. */
public final class RoamingFieldsClosure {

    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,31}");
    private final Set<String> fields = new TreeSet<>();

    private RoamingFieldsClosure() {}

    static List<String> main(RawYsmModel raw) throws IOException {
        // The imported 0.1.2 bytecode was checked before its projection to the legacy interpreter.
        if (raw.properties != null && raw.properties.hasRoamingDeclaration)
            return List.copyOf(raw.properties.roamingFields);
        var inventory = playerPrograms(raw);
        // Historical payloads can still carry declarations without the original programs.
        if (raw.properties != null) inventory.fields.addAll(raw.properties.roamingFields);
        return List.copyOf(inventory.fields);
    }

    // RoamingFieldsClosure.java:19-27. The network patch budget does not constrain a model declaration.
    public static void requireDeclaration(String targetId, List<String> declared) throws IOException {
        String previous = "";
        for (String name : declared) {
            if (name == null || !NAME.matcher(name)
                .matches() || previous.compareTo(name) >= 0)
                throw new IOException("Invalid or unordered roaming declaration for " + targetId + ": " + name);
            previous = name;
        }
    }

    // RoamingFieldsClosure.java:44-51,66-77. MAIN includes shared functions and controllers.
    // fp_arm names participate in validation but are not part of the persisted declaration.
    public static void requireSelf(String targetId, List<String> declared, Collection<String> main,
        Collection<String> arm) throws IOException {
        var sorted = new TreeSet<>(main);
        var all = new TreeSet<>(sorted);
        all.addAll(arm);
        requireDeclaration(targetId, List.copyOf(all));
        if (!declared.equals(List.copyOf(sorted)))
            throw new IOException("Roaming declaration does not match MAIN programs for " + targetId);
    }

    // Raw source compatibility. Admitted MXC targets call the overload above on the original program symbols.
    public static void requireSelf(RawYsmModel raw) throws IOException {
        if (!raw.properties.roamingFields.equals(List.copyOf(playerPrograms(raw).fields)))
            throw new IOException("Roaming declaration does not match MAIN programs for player");
    }

    // DefaultAnimationRuntime.java:108-132 borrows clips and the first callable per name.
    // Event-only handlers, controllers, physics and settings remain private to the default target.
    public static List<String> borrowedMain(RawYsmModel raw) throws IOException {
        var inventory = mainClips(raw);
        var names = new HashSet<String>();
        for (var entry : raw.functionFiles.entrySet()) {
            String name = entry.getKey();
            int separator = name.indexOf('@');
            if (separator == 0) continue;
            if (names.add(separator < 0 ? name : name.substring(0, separator))) inventory.function(entry.getValue());
        }
        inventory.validateNames();
        return List.copyOf(inventory.fields);
    }

    // ExpressionSet.java:17-24 selects all player animation files other than fp_arm for MAIN.
    private static RoamingFieldsClosure mainClips(RawYsmModel raw) {
        var inventory = new RoamingFieldsClosure();
        raw.mainEntity.animationFiles.forEach((key, file) -> { if (!"fp_arm".equals(key)) inventory.clips(file); });
        return inventory;
    }

    private void function(RawDataFile file) {
        if (file != null && file.data != null)
            source(new String(file.data, StandardCharsets.UTF_8), SourceMode.USER_FUNCTION);
    }

    private static RoamingFieldsClosure playerPrograms(RawYsmModel raw) throws IOException {
        var inventory = mainClips(raw);
        var player = raw.mainEntity;
        for (var file : player.animationControllerFiles) {
            if (file != null) inventory.controllers(file.controllers.values());
        }
        for (var entry : raw.functionFiles.entrySet()) {
            String name = entry.getKey();
            // ModelProgramInventory.java:450-492. An unknown suffix leaves a named callable intact.
            if (name.startsWith("@") && MolangEventCatalog.declaredSuffix(name.substring(1)) == null) continue;
            inventory.function(entry.getValue());
        }
        inventory.physics(player.physics);
        if (raw.properties != null) inventory.settings(raw.properties.extraAnimationButtons);
        inventory.validateNames();
        var arm = new RoamingFieldsClosure();
        arm.clips(player.animationFiles.get("fp_arm"));
        arm.validateNames();
        return inventory;
    }

    private void validateNames() throws IOException {
        for (String name : fields) {
            if (!NAME.matcher(name)
                .matches()) throw new IOException("Invalid roaming field for player: " + name);
        }
    }

    /** Older 1.7 payloads have no declaration. Reuse the folder parser so metadata never becomes code. */
    public static Set<String> legacy(ModelData data, WheelDeclarations.Values declarations) {
        var inventory = new RoamingFieldsClosure();
        if (declarations != null) inventory.settings(declarations.buttons);
        data.getPreParsedAnimations()
            .forEach(inventory::animationFile);
        data.getAnimation()
            .forEach((key, bytes) -> {
                if (bytes == null || bytes.length == 0
                    || key.startsWith(ModelData.PROJECTILE_KEY_PREFIX)
                    || key.startsWith(ModelData.VEHICLE_KEY_PREFIX)
                    || "fp_arm".equals(key)) return;
                try {
                    if (YsmControllerResources.isControllerResource(key)) {
                        var controllers = new LinkedHashMap<String, RawAnimationController>();
                        YSMFolderDeserializer.parseAnimationControllers(bytes, controllers);
                        inventory.controllers(controllers.values());
                    } else {
                        inventory.animationFile(key, YSMFolderDeserializer.parseAnimations(bytes, false));
                    }
                } catch (RuntimeException malformed) {
                    // Legacy installation isolates bad files. Its animation loader owns the diagnostic and fallback.
                }
            });
        inventory.fields.removeIf(
            name -> !NAME.matcher(name)
                .matches());
        return inventory.fields;
    }

    private void physics(PlayerPhysics physics) throws IOException {
        if (physics != null) physics.collectRoamingFields(fields);
    }

    // AnimationPrograms.java:38-77. The embedded engine also consumes anim_speed and anim_time_update.
    private void animationFile(String key, RawAnimationFile file) {
        if (file == null || "fp_arm".equals(key)
            || key.startsWith(ModelData.PROJECTILE_KEY_PREFIX)
            || key.startsWith(ModelData.VEHICLE_KEY_PREFIX)) return;
        clips(file);
    }

    private void clips(RawAnimationFile file) {
        if (file == null) return;
        for (var clip : file.animations.values()) {
            if (clip == null) continue;
            sample(clip.blendWeight);
            sample(clip.animSpeed);
            sample(clip.animTimeUpdate);
            for (var bone : clip.boneAnimations) {
                frames(bone.rotation);
                frames(bone.position);
                frames(bone.scale);
            }
            for (var frame : clip.timelineEvents) frame.events.forEach(this::instruction);
        }
    }

    private void frames(List<RawKeyframe> frames) {
        for (var frame : frames) {
            if (frame.hasPreData && frame.preData != null) for (Object value : frame.preData) sample(value);
            if (frame.postData != null) for (Object value : frame.postData) sample(value);
        }
    }

    // ModelProgramInventory.java:422-448,495-518. Conditions and actions belong to the inventory, display text does
    // not.
    private void controllers(Collection<RawAnimationController> controllers) {
        for (var controller : controllers) {
            for (var state : controller.states) {
                for (var entry : YSMBinarySerializer.orderedEntries(state.animationEntries, state.animations))
                    sample(entry.value);
                for (var entry : YSMBinarySerializer.orderedEntries(state.transitionEntries, state.transitions))
                    sample(entry.value);
                state.onEntry.forEach(this::instruction);
                state.onExit.forEach(this::instruction);
            }
        }
    }

    private void settings(List<RawYsmModel.ExtraAnimationButton> buttons) {
        if (buttons == null) return;
        for (var button : buttons) {
            if (button == null || button.forms == null) continue;
            for (var form : button.forms) {
                if (form == null) continue;
                sample(form.defaultValue);
                if (form.labels != null) form.labels.values()
                    .forEach(this::instruction);
            }
        }
    }

    private void sample(Object value) {
        if (value instanceof String expression) source(expression, SourceMode.EXPRESSION);
    }

    private void instruction(String value) {
        source(value, SourceMode.INSTRUCTION);
    }

    private void source(String text, SourceMode mode) {
        // All four spellings contain an R and a dot. Avoid parsing the unrelated bulk of numeric animation curves.
        if (text == null || text.indexOf('.') < 0 || text.indexOf('r') < 0 && text.indexOf('R') < 0) return;
        try {
            for (var ref : MolangFrontend.modelReferences(text, mode)) {
                if (ref.domain() == ProgramNode.SymbolDomain.INSTANCE
                    && MolangNames.isReservedRoamingSlot(ref.name())) {
                    fields.add(MolangNames.roamingMember(ref.name()));
                }
            }
        } catch (MolangFrontendException malformed) {
            // The legacy interpreter still owns execution. A failed source does not declare additional fields.
        }
    }
}
