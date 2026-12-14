package software.bernie.geckolib3.geo.raw.pojo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fox.ysmu.nativebridge.NativeModel;

public class RawGeoModel {

    @JsonIgnore
    public transient NativeModel.Resource nativeResource;
    @JsonIgnore
    public transient boolean nativeIncludeModelInfo;

    private FormatVersion formatVersion;
    private MinecraftGeometry[] minecraftGeometry;

    @JsonProperty("format_version")
    public FormatVersion getFormatVersion() {
        return formatVersion;
    }

    @JsonProperty("format_version")
    public void setFormatVersion(FormatVersion value) {
        this.formatVersion = value;
    }

    @JsonProperty("minecraft:geometry")
    public MinecraftGeometry[] getMinecraftGeometry() {
        return minecraftGeometry;
    }

    @JsonProperty("minecraft:geometry")
    public void setMinecraftGeometry(MinecraftGeometry[] value) {
        this.minecraftGeometry = value;
    }
}
