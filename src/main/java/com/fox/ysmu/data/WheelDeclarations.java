package com.fox.ysmu.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.google.gson.Gson;

import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;

/**
 * A detached snapshot of the settings declarations, never an image or geometry resource.
 * Upstream ModelInfoView:69-87,133-142 keeps ordered pairs, buttons/forms and classifications together.
 * The legacy channel has no manifest, so it carries this independent JSON section in its encrypted container.
 * No dispatch, form or roaming-variable rules live in this transport object.
 */
public final class WheelDeclarations {

    private static final Gson GSON = new Gson();
    private static final Pattern REPLACEMENT_DOMAIN = Pattern
        .compile("render_target_kind_(projectile|vehicle)/[0-9a-f]{16}/main");
    private final String json;
    private final Map<String, String> replacementDomains;

    public static final class Values {

        // CatalogModelMetadata.java:11-29. Keep searchable text available before loading the geometry.
        public ExtraInfo catalogInfo;
        public String sha256 = "";
        public String stableModelId = "";
        public boolean hasRoamingDeclaration;
        public List<String> roamingFields = new ArrayList<>();
        // The 1.7 legacy envelope flattens render targets to one key per match. Carry their original
        // DefaultAnimationKey.java:31-39 domain in its existing optional JSON declarations section.
        public Map<String, String> replacementDomains;
        public Map<String, String> animations = new LinkedHashMap<>();
        public List<RawYsmModel.ExtraAnimationButton> buttons = new ArrayList<>();
        public List<RawYsmModel.ExtraAnimationClassify> classifies = new ArrayList<>();
    }

    private WheelDeclarations(Values values) {
        replacementDomains = checkedDomains(values.replacementDomains);
        // Serializing once detaches all nested mutable forms/maps from the parser's raw model.
        json = GSON.toJson(values);
    }

    private static Map<String, String> checkedDomains(Map<String, String> domains) {
        if (domains == null || domains.isEmpty()) return Map.of();
        // DefaultAnimationKey.java:31-39. Only replacement targets use a kind/match digest. The
        // flattened 1.7 JSON must not redirect a player key or mix a projectile and a vehicle.
        var copy = new LinkedHashMap<String, String>();
        domains.forEach((key, domain) -> {
            var match = REPLACEMENT_DOMAIN.matcher(domain == null ? "" : domain);
            if (key == null || !match.matches()) throw new IllegalArgumentException("Invalid replacement domain");
            String prefix = match.group(1)
                .equals("projectile") ? ModelData.PROJECTILE_KEY_PREFIX : ModelData.VEHICLE_KEY_PREFIX;
            if (!key.startsWith(prefix) || key.substring(prefix.length())
                .isBlank()) {
                throw new IllegalArgumentException("Invalid replacement key");
            }
            copy.put(key, domain);
        });
        return Collections.unmodifiableMap(copy);
    }

    Map<String, String> replacementDomains() {
        return replacementDomains;
    }

    public static WheelDeclarations snapshot(Values values) {
        return new WheelDeclarations(values);
    }

    public static WheelDeclarations empty() {
        return new WheelDeclarations(new Values());
    }

    public static WheelDeclarations from(RawYsmModel.RawProperties properties) {
        return from(properties, properties == null ? null : properties.roamingFields);
    }

    public static WheelDeclarations from(RawYsmModel.RawProperties properties, List<String> fields) {
        return from(properties, fields, null);
    }

    public static WheelDeclarations from(RawYsmModel.RawProperties properties, List<String> fields,
        ExtraInfo catalogInfo) {
        return from(properties, fields, catalogInfo, Map.of());
    }

    public static WheelDeclarations from(RawYsmModel.RawProperties properties, List<String> fields,
        ExtraInfo catalogInfo, Map<String, String> replacementDomains) {
        return from(properties, fields, catalogInfo, replacementDomains, null);
    }

    public static WheelDeclarations from(RawYsmModel.RawProperties properties, List<String> fields,
        ExtraInfo catalogInfo, Map<String, String> replacementDomains, String sourceRevision) {
        Values values = new Values();
        values.catalogInfo = catalogInfo;
        if (!replacementDomains.isEmpty()) values.replacementDomains = replacementDomains;
        values.roamingFields = fields == null ? new ArrayList<>() : fields;
        if (properties != null) {
            values.hasRoamingDeclaration = properties.hasRoamingDeclaration;
            values.sha256 = sourceRevision == null ? properties.sha256 : sourceRevision;
            values.stableModelId = properties.stableModelId == null ? "" : properties.stableModelId;
            values.animations = properties.extraAnimations;
            values.buttons = properties.extraAnimationButtons;
            values.classifies = properties.extraAnimationClassifies;
        }
        return new WheelDeclarations(values);
    }

    public static WheelDeclarations decode(String json) {
        Values values = GSON.fromJson(json, Values.class);
        if (values == null || values.sha256 == null
            || values.animations == null
            || values.buttons == null
            || values.classifies == null) {
            throw new IllegalArgumentException("Incomplete wheel declarations");
        }
        if (values.stableModelId == null) {
            values.stableModelId = "";
        }
        if (values.roamingFields == null) values.roamingFields = new ArrayList<>();
        for (RawYsmModel.ExtraAnimationButton button : values.buttons) {
            if (button == null || button.forms == null) {
                throw new IllegalArgumentException("Incomplete wheel button");
            }
            for (RawYsmModel.ConfigForm form : button.forms) {
                if (form == null || form.labels == null) {
                    throw new IllegalArgumentException("Incomplete wheel form");
                }
            }
        }
        for (RawYsmModel.ExtraAnimationClassify classify : values.classifies) {
            if (classify == null || classify.extras == null) {
                throw new IllegalArgumentException("Incomplete wheel classification");
            }
        }
        return new WheelDeclarations(values);
    }

    public String encode() {
        return json;
    }

    /** Each consumer gets a fresh deep copy, with declaration order preserved explicitly. */
    public Values values() {
        Values values = GSON.fromJson(json, Values.class);
        values.animations = new LinkedHashMap<>(values.animations);
        values.roamingFields = new ArrayList<>(values.roamingFields);
        for (RawYsmModel.ExtraAnimationClassify classify : values.classifies) {
            classify.extras = new LinkedHashMap<>(classify.extras);
        }
        for (RawYsmModel.ExtraAnimationButton button : values.buttons) {
            for (RawYsmModel.ConfigForm form : button.forms) {
                form.labels = new LinkedHashMap<>(form.labels);
            }
        }
        return values;
    }
}
