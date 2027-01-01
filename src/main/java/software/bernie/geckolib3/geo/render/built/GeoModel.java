package software.bernie.geckolib3.geo.render.built;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import javax.annotation.Nullable;

import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import software.bernie.geckolib3.geo.raw.pojo.ModelProperties;

public class GeoModel implements Serializable {

    private static final long serialVersionUID = 42L;
    public List<GeoBone> topLevelBones = new ArrayList<>();
    public List<GeoBone> leftHandBones = new ObjectArrayList<>();
    public List<GeoBone> rightHandBones = new ObjectArrayList<>();
    public List<GeoBone> elytraBones = new ObjectArrayList<>();
    @Nullable
    public GeoBone firstPersonHead = null;
    @Nullable
    public GeoBone firstPersonViewLocator = null;
    public ModelProperties properties;

    /**
     * YSMU: the {@code com.fox.ysmu.nativebridge.NativeGeometry} handle whose bake produced this model, or
     * {@code 0} when the model came from the Java {@code Converter}+{@code GeoBuilder} path (or from the
     * baked-geometry cache).
     * <p>
     * {@code transient} on purpose: the client's baked-geometry cache writes this graph with default Java
     * serialisation, and a deserialised entry has no native geometry behind it, so it must come back as
     * {@code 0}. The renderer's native fast path gates on {@code nativeHandle != 0}; the Java path never
     * reads the field. The owning build, preview or installed model releases this handle when discarded.
     * The engine cache cannot enumerate handles still borrowed by a worker (upstream NativeObject.java:11-18).
     */
    public transient long nativeHandle = 0L;
    public transient PlayerPhysics.Prepared playerPhysics;

    // GeoModelState.java:54-61,78-85. The baked tree is complete at publication. Keep the
    // render order on that geometry, including distinct bones with the same name.
    private transient volatile List<GeoBone> sortedBones;

    public List<GeoBone> sortedBones() {
        List<GeoBone> order = sortedBones;
        if (order == null) {
            var bones = new ArrayList<GeoBone>();
            for (GeoBone root : topLevelBones) appendBones(root, bones);
            sortedBones = order = Collections.unmodifiableList(bones);
        }
        return order;
    }

    private static void appendBones(GeoBone bone, List<GeoBone> order) {
        order.add(bone);
        for (GeoBone child : bone.childBones) appendBones(child, order);
    }

    /**
     * Lazily built locator-group index, keyed by group base name (see {@link #locatorGroup(String)}).
     * <p>
     * {@code transient} on purpose: this graph is written to the client's baked-geometry cache with default Java
     * serialisation, and the accessor rebuilds the index from {@link #topLevelBones} on demand. A field that took
     * part in serialisation would either change the cache ABI or come back {@code null} from an entry written before
     * it existed; a transient one is simply absent from both old and new streams, so the bytes on disk are
     * unchanged and every deserialised model can answer the same query.
     * <p>
     * Concurrent because the accessors are on the per-frame draw path (head rotation, head/hand layers) and the
     * builder for the map is another renderer's model: a plain map guarded by {@code synchronized} was a lock on
     * every lookup, which is the defensive synchronization upstream removed from its hot paths in
     * {@code b844fed3} ("细化热路径并发契约，消除防御性同步").
     */
    private transient volatile ConcurrentMap<String, List<GeoBone>> locatorGroups;

    /** {@link #locatorGroupRoots(String)} results, keyed like {@link #locatorGroups}. */
    private transient volatile ConcurrentMap<String, List<GeoBone>> locatorRootGroups;

    public boolean hasTopLevelBone(String name) {
        return topLevelBones.stream()
            .anyMatch(bone -> bone.name.equals(name));
    }

    public Optional<GeoBone> getTopLevelBone(String name) {
        for (GeoBone bone : topLevelBones) {
            if (bone.name.equals(name)) {
                return Optional.of(bone);
            }
        }
        return Optional.empty();
    }

    public Optional<GeoBone> getBone(String name) {
        for (GeoBone bone : topLevelBones) {
            GeoBone optionalBone = getBoneRecursively(name, bone);
            if (optionalBone != null) {
                return Optional.of(optionalBone);
            }
        }
        return Optional.empty();
    }

    /**
     * Every bone in one locator group, in model traversal order - the port's version of the grouping upstream derives
     * from a bone's name.
     * <p>
     * Upstream registers named locator groups on its model state and resolves a bone to a group by <b>stripping the
     * bone name's trailing digits</b> and matching the remainder
     * ({@code tmp/YesSteveModel-dev-1.20/.../geckolib3/geo/render/built/GeoLocatorType.java:34-47}); its humanoid
     * groups are {@code Head}, {@code LeftHandLocator}, {@code RightHandLocator}, {@code BackpackLocator},
     * {@code ElytraLocator}, {@code PistolLocator}, {@code RifleLocator}, {@code LeftWaistLocator},
     * {@code RightWaistLocator}, {@code LeftShoulderLocator}, {@code RightShoulderLocator}, {@code BladeLocator} and
     * {@code SheathLocator} ({@code client/model/locator/PlayerLocator.java:13-25}). So {@code Head2} belongs to the
     * {@code Head} group and {@code LeftHandLocator2} to {@code LeftHandLocator} - a pack expresses "another one" by
     * numbering the bone, and upstream's consumers act on every member of the group
     * ({@code client/entity/CustomHumanoidEntity.java:68-89} rotates each head; the item-in-hand layer draws the held
     * stack at each hand locator).
     * <p>
     * The rule is the exact one upstream applies, including the edge cases: a bone whose name is all digits keeps its
     * name (no group matches it), a name with no trailing digits must equal {@code baseName} exactly, and an empty or
     * {@code null} name matches nothing.
     * <p>
     * <b>Usage for consumers</b> (e.g. the head group rotation in
     * {@code CustomPlayerModel#codeAnimation} or a layer that wants every hand locator):
     *
     * <pre>
     * {@code
     * for (GeoBone bone : model.locatorGroup("Head")) {
     *     // same GeoBone instances the AnimationProcessor registers - writing a rotation here reaches the draw
     * }
     * }
     * </pre>
     *
     * The returned list is unmodifiable and cached; it is empty when the model declares no matching bone, which is
     * what every existing call site already treats as "no locator".
     * <p>
     * The three legacy chains this model already carried ({@link #leftHandBones}, {@link #rightHandBones},
     * {@link #elytraBones}) are untouched and keep their current meaning: one upward parent chain for the first
     * exact-named locator. This accessor is the upstream-shaped alternative and can be wired consumer by consumer.
     *
     * @param baseName group name without a numeric suffix, e.g. {@code "Head"} or {@code "LeftHandLocator"}
     * @return the group's bones in traversal ({@code topLevelBones} then {@code childBones}) order; empty if none
     */
    public List<GeoBone> locatorGroup(String baseName) {
        if (baseName == null || baseName.isEmpty()) {
            return Collections.emptyList();
        }
        ConcurrentMap<String, List<GeoBone>> groups = this.locatorGroups;
        if (groups == null) {
            groups = new ConcurrentHashMap<>();
            this.locatorGroups = groups;
        }
        List<GeoBone> group = groups.get(baseName);
        if (group != null) {
            return group;
        }
        ArrayList<GeoBone> found = new ArrayList<>(2);
        for (GeoBone topLevelBone : topLevelBones) {
            collectLocatorGroup(baseName, topLevelBone, found);
        }
        List<GeoBone> built = found.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(found);
        group = groups.putIfAbsent(baseName, built);
        return group != null ? group : built;
    }

    private static void collectLocatorGroup(String baseName, GeoBone bone, List<GeoBone> found) {
        if (bone == null) {
            return;
        }
        if (baseName.equals(GeoLocatorType.groupName(bone.name))) {
            found.add(bone);
        }
        for (GeoBone childBone : bone.childBones) {
            collectLocatorGroup(baseName, childBone, found);
        }
    }

    /** GeoModel.java:40-70,88-98. The deserialized 1.7 cache binds its domain at publication. */
    private transient GeoLocatorType locatorType;
    private transient Map<Integer, GeoBone> passengerBones;

    public void bindLocators(GeoLocatorType type) {
        locatorType = type;
        passengerBones = null;
        if (type instanceof VehicleLocator vehicle) {
            passengerBones = new HashMap<>();
            for (GeoBone bone : locatorGroup(vehicle.passenger)) {
                int seat = vehicle.passengerSeat(bone.name);
                if (seat >= 0) passengerBones.put(seat, bone);
            }
        }
    }

    public GeoLocatorType locatorType() {
        return locatorType;
    }

    public List<GeoBone> locatorGroup(GeoLocator locator) {
        return locator != null && locator.type() == locatorType ? locatorGroup(locator.name())
            : Collections.emptyList();
    }

    /** The Java renderer consumes a bone directly instead of a native matrix index. */
    @Nullable
    public GeoBone passengerBone(int seat) {
        return passengerBones == null ? null : passengerBones.get(seat);
    }

    /**
     * The top-most members of one locator group: the members that have no ancestor in the same group.
     * <p>
     * Use this instead of {@link #locatorGroup(String)} whenever the caller <em>transforms or draws</em> at each
     * member: a bone's own transform already moves its descendants, so applying the same transform to a nested member
     * applies it twice. That is not hypothetical - the LaPluma pack has {@code Head3} under {@code FaceHead} under
     * {@code Head}, so a per-member head rotation made {@code Head3} follow the camera twice and the head visibly
     * misaligned when turning (regression from the "rotate every locator group member" change). Upstream's literal
     * per-member loop ({@code CustomHumanoidEntity.java:68-89}) has the same double-apply for a nested member; this
     * accessor keeps the intent of that change - numbered extra heads such as {@code Head2} declared as siblings or
     * top-level bones still rotate - while applying the transform once per root.
     * <p>
     * A group with no nesting returns the same list {@link #locatorGroup(String)} does.
     *
     * @param baseName group name without a numeric suffix, e.g. {@code "Head"} or {@code "LeftHandLocator"}
     * @return the group's top-most bones in traversal order; empty if none
     */
    public List<GeoBone> locatorGroupRoots(String baseName) {
        if (baseName == null || baseName.isEmpty()) {
            return Collections.emptyList();
        }
        ConcurrentMap<String, List<GeoBone>> cachedRoots = this.locatorRootGroups;
        if (cachedRoots == null) {
            cachedRoots = new ConcurrentHashMap<>();
            this.locatorRootGroups = cachedRoots;
        }
        List<GeoBone> roots = cachedRoots.get(baseName);
        if (roots != null) {
            return roots;
        }
        List<GeoBone> group = locatorGroup(baseName);
        if (group.isEmpty()) {
            return group;
        }
        ArrayList<GeoBone> built = new ArrayList<>(group.size());
        for (GeoBone bone : group) {
            boolean nested = false;
            for (GeoBone ancestor = bone.parent; ancestor != null; ancestor = ancestor.parent) {
                if (group.contains(ancestor)) {
                    nested = true;
                    break;
                }
            }
            if (!nested) {
                built.add(bone);
            }
        }
        roots = Collections.unmodifiableList(built);
        List<GeoBone> previous = cachedRoots.putIfAbsent(baseName, roots);
        return previous != null ? previous : roots;
    }

    private GeoBone getBoneRecursively(String name, GeoBone bone) {
        if (bone.name.equals(name)) {
            return bone;
        }
        for (GeoBone childBone : bone.childBones) {
            if (childBone.name.equals(name)) {
                return childBone;
            }
            GeoBone optionalBone = getBoneRecursively(name, childBone);
            if (optionalBone != null) {
                return optionalBone;
            }
        }
        return null;
    }
}
