// YSMU JNI adaptation of modules/lib-jni/src/physics/physics.cc:14-201 at 6d67a18.
// One Java installation owns the resolved asset and the source worlds. No global handle registry.
#include <jni.h>
#include <physics/physics.h>
#include <stdexcept>
#include <string>
#include <string_view>

#include "device_quality.h"

namespace ysm::lib::physics_bridge {
physics::AssetDesc DecodeCompiledSpec(std::string_view bytes, size_t dynamic_count);
}

namespace {
using namespace ysm::physics;
struct Installation {
    std::unique_ptr<PhysicsTemplate> pending;
    std::shared_ptr<const PhysicsAsset> asset;
    std::array<std::unique_ptr<PhysicsWorld>, 4> worlds;
    std::vector<float> pose, parameters, delta;
    std::array<bool, 4> debug{};

    Installation(AssetDesc desc, size_t count)
        : pose(desc.bones.size() * kBoneAttributeFloats), parameters(desc.slots.size()),
          delta(count * kBoneDeltaFloats) {
        InitializePhysics();
        if (desc.initial_slots.empty()) asset = std::make_shared<PhysicsAsset>(std::move(desc));
        else pending = std::make_unique<PhysicsTemplate>(std::move(desc));
    }

    auto indices() const { return pending ? pending->DynamicBoneIndices() : asset->DynamicBoneIndices(); }
};

void require(bool condition) {
    if (!condition) throw std::invalid_argument("Invalid physics buffer or installation");
}

void fail(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    if (auto cls = env->FindClass(type)) env->ThrowNew(cls, message);
}

template<class F>
auto guarded(JNIEnv* env, F task) -> decltype(task()) {
    try {
        return task();
    } catch (const std::bad_alloc&) {
        fail(env, "java/lang/OutOfMemoryError", "Physics allocation failed");
    } catch (const std::exception& error) {
        fail(env, "java/lang/IllegalArgumentException", error.what());
    } catch (...) {
        fail(env, "java/lang/IllegalStateException", "Unknown physics failure");
    }
    return {};
}

void read(JNIEnv* env, jfloatArray input, std::vector<float>& values) {
    require((input ? env->GetArrayLength(input) : 0) == values.size());
    if (!values.empty()) env->GetFloatArrayRegion(input, 0, static_cast<jsize>(values.size()), values.data());
    require(!env->ExceptionCheck());
}
} // namespace

#define ENTRY(name) JNICALL Java_com_fox_ysmu_nativebridge_NativePhysics_##name
extern "C" {
// NativeRuntime.java:91-120. No physics state or solver initialization is needed for the probe.
JNIEXPORT jint JNICALL Java_com_fox_ysmu_nativebridge_DeviceQuality_nClassifyDevice(JNIEnv*, jclass, jlong heap) {
    try {
        return static_cast<jint>(ysmu::device::QueryDeviceQuality(heap));
    } catch (...) {
        return static_cast<jint>(ysmu::device::DeviceQuality::kUnknown);
    }
}

JNIEXPORT jlong ENTRY(nCreate)(JNIEnv* env, jclass, jbyteArray data, jshortArray indices,
                               jint bones, jint initial, jint parameters) {
    return guarded(env, [&]() -> jlong {
        require(data && indices);
        std::string bytes(env->GetArrayLength(data), '\0');
        env->GetByteArrayRegion(data, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
        require(!env->ExceptionCheck());
        const auto count = env->GetArrayLength(indices);
        auto desc = ysm::lib::physics_bridge::DecodeCompiledSpec(bytes, count);
        require(desc.bones.size() == bones && desc.slots.size() == parameters && desc.initial_slots.size() == initial);
        auto state = std::make_unique<Installation>(std::move(desc), count);
        auto sorted = state->indices();
        require(sorted.size() == count);
        if (count) env->SetShortArrayRegion(indices, 0, count, reinterpret_cast<const jshort*>(sorted.data()));
        if (env->ExceptionCheck()) return 0;
        return reinterpret_cast<jlong>(state.release());
    });
}

// modules/lib-jni/src/physics/physics.cc:61-90. Read the solver's verified layout even before resolve.
JNIEXPORT jboolean ENTRY(nLayout)(JNIEnv* env, jclass, jlong ptr, jintArray parents, jfloatArray pivots,
                                jintArray bindings, jintArray children) {
    return guarded(env, [&]() -> jboolean {
        auto state = reinterpret_cast<Installation*>(ptr);
        require(state && parents && pivots && bindings && children);
        auto write = [&](const auto& binding) {
            auto bones = binding.Bones();
            auto bodies = binding.Bodies();
            auto constrained = binding.HardLimitChildren();
            require(env->GetArrayLength(parents) == bones.size() && env->GetArrayLength(pivots) == bones.size() * 3
                && env->GetArrayLength(bindings) == bodies.size() * 2 && env->GetArrayLength(children) == constrained.size());
            std::vector<jint> indices;
            std::vector<jfloat> meters;
            for (const auto& bone : bones) {
                indices.push_back(bone.parent_index);
                for (float pixel : bone.geom_pivot_px) meters.push_back(pixel / 16.f);
            }
            auto put = [&](jintArray output) {
                if (!indices.empty()) env->SetIntArrayRegion(output, 0, static_cast<jsize>(indices.size()), indices.data());
                require(!env->ExceptionCheck());
                indices.clear();
            };
            put(parents);
            if (!meters.empty()) env->SetFloatArrayRegion(pivots, 0, static_cast<jsize>(meters.size()), meters.data());
            require(!env->ExceptionCheck());
            for (const auto& body : bodies) {
                indices.push_back(body.bone_index);
                indices.push_back(body.immobile_ref_bone_index);
            }
            put(bindings);
            indices.assign(constrained.begin(), constrained.end());
            put(children);
        };
        if (state->pending) write(*state->pending);
        else write(*state->asset);
        return JNI_TRUE;
    });
}

JNIEXPORT jboolean ENTRY(nResolve)(JNIEnv* env, jclass, jlong ptr, jfloatArray initial) {
    return guarded(env, [&]() -> jboolean {
        auto state = reinterpret_cast<Installation*>(ptr);
        require(state && state->pending);
        std::vector<float> values(state->pending->InitialCount());
        read(env, initial, values);
        try {
            state->asset = state->pending->Resolve(values);
            state->pending.reset();
            return JNI_TRUE;
        } catch (const ConfigurationFailure&) {
            return JNI_FALSE;
        }
    });
}

JNIEXPORT jint ENTRY(nProcess)(JNIEnv* env, jclass, jlong ptr, jint source, jint action, jdouble dt,
        jdouble x, jdouble y, jdouble z, jfloat qx, jfloat qy, jfloat qz, jfloat qw,
        jfloatArray attributes, jfloatArray parameters, jfloatArray output, jintArray diagnostic) {
    return guarded(env, [&]() -> jint {
        auto state = reinterpret_cast<Installation*>(ptr);
        require(state && source >= 0 && source < state->worlds.size() && action >= 0 && action <= 3);
        require(diagnostic && env->GetArrayLength(diagnostic) == 2);
        auto sample = static_cast<SampleAction>(action);
        EntityRootTransform root{{x,y,z}, {qx,qy,qz,qw}};
        read(env, attributes, state->pose);
        auto invalid = [&](InputDiagnostic error) {
            jint pair[] = {static_cast<jint>(error.reason), error.bone_index};
            env->SetIntArrayRegion(diagnostic, 0, 2, pair);
            return static_cast<jint>(StepResult::kInvalidInput);
        };
        if (state->pending) {
            require(sample == SampleAction::kHold);
            auto result = state->pending->ValidateInput(root, 0, state->pose);
            return result.reason == InvalidInputReason::kNone ? static_cast<jint>(StepResult::kSkipped) : invalid(result);
        }
        auto& world = state->worlds[source];
        if (!world) {
            try {
                world = std::make_unique<PhysicsWorld>(state->asset);
                if (state->debug[source]) world->SetDebugContactCapture(true);
            } catch (const WorldCreationFailure&) {
                return -1;
            }
        }
        std::span<const float> batch;
        if (sample == SampleAction::kReset || sample == SampleAction::kAdvance) {
            read(env, parameters, state->parameters);
            batch = state->parameters;
        }
        require(output && env->GetArrayLength(output) == state->delta.size());
        auto result = world->Process(sample, root, dt, state->pose, state->delta, batch);
        if (result == StepResult::kInvalidInput) return invalid(world->LastInvalidInput());
        if (result == StepResult::kSolverFault) world.reset();
        if (result == StepResult::kOk && !state->delta.empty())
            env->SetFloatArrayRegion(output, 0, static_cast<jsize>(state->delta.size()), state->delta.data());
        return static_cast<jint>(result);
    });
}

// Detached contact, constraint and gravity data from physics.cc:183-287.
JNIEXPORT void ENTRY(nCapture)(JNIEnv* env, jclass, jlong ptr, jint source, jboolean enable) {
    guarded(env, [&]() {
        auto state = reinterpret_cast<Installation*>(ptr);
        require(state && source >= 0 && source < state->worlds.size());
        if (auto& world = state->worlds[source]) world->SetDebugContactCapture(enable);
        state->debug[source] = enable;
        return 0;
    });
}

JNIEXPORT jint ENTRY(nSnapshot)(JNIEnv* env, jclass, jlong ptr, jint source, jfloatArray output,
        jlongArray observed, jlongArray touching, jfloatArray gravity_factors) {
    return guarded(env, [&]() -> jint {
        auto state = reinterpret_cast<Installation*>(ptr);
        require(state && source >= 0 && source < state->worlds.size() && state->worlds[source]);
        const auto snapshot = state->worlds[source]->ReadDebugSnapshot(gravity_factors != nullptr);
        if (!snapshot.contacts) return -2;
        const auto& contacts = *snapshot.contacts;
        constexpr size_t kBodyStride = 23, kJointStride = 52, kDistanceJointStride = 15;
        const size_t value_count = snapshot.gravity.size() + kBodyStride * snapshot.bodies.size() +
                                   kJointStride * snapshot.joints.size() + kDistanceJointStride * snapshot.distance_joints.size();
        require(output && observed && touching && size_t(env->GetArrayLength(output)) == value_count &&
                       (!gravity_factors || size_t(env->GetArrayLength(gravity_factors)) == snapshot.bodies.size()) &&
                       size_t(env->GetArrayLength(observed)) == contacts.observed.size() &&
                       size_t(env->GetArrayLength(touching)) == contacts.touching.size());
        std::vector<float> values;
        values.reserve(value_count);
        values.append_range(snapshot.gravity);
        for (const auto& body : snapshot.bodies) {
            values.push_back(static_cast<float>(body.mode));
            values.push_back(static_cast<float>(body.shape_type));
            values.append_range(body.shape_params);
            values.append_range(body.position);
            values.append_range(body.rotation);
            values.push_back(body.effective_scale);
            values.push_back(static_cast<float>(body.disable_reason));
            values.push_back(body.active ? 1.f : 0.f);
            values.append_range(std::array{body.gravity_scale, body.gravity_falloff, body.immobile,
                                           body.linear_decay_rate, body.angular_decay_rate, body.friction, body.restitution});
            values.push_back(body.mass);
        }
        for (const auto& joint : snapshot.joints) {
            values.push_back(joint.body_a);
            values.push_back(joint.body_b);
            values.push_back(static_cast<float>(joint.limit));
            values.append_range(joint.anchor_a);
            values.append_range(joint.anchor_b);
            values.append_range(joint.frame_a);
            values.append_range(joint.animation_target_axis);
            values.push_back(joint.enabled ? 1.f : 0.f);
            values.push_back(static_cast<float>(joint.hard_limit_child));
            values.append_range(std::array{joint.twist, joint.swing_y, joint.swing_z, joint.axis_angle});
            values.push_back(static_cast<float>(joint.disable_reason));
            values.push_back(joint.active ? 1.f : 0.f);
            values.push_back(static_cast<float>(joint.target_pose));
            values.push_back(joint.cone_half_angle);
            values.append_range(joint.lin_spring_p1);
            values.append_range(joint.lin_spring_p2);
            values.append_range(joint.ang_spring_p1);
            values.append_range(joint.ang_spring_p2);
            values.append_range(joint.target_position_cs);
            values.append_range(joint.target_rotation_cs);
            values.append_range(joint.rot_limit);
            values.push_back(joint.translation_locked ? 1.f : 0.f);
        }
        for (const auto& joint : snapshot.distance_joints) {
            values.push_back(joint.body_a);
            values.push_back(joint.body_b);
            values.append_range(joint.anchor_a);
            values.append_range(joint.anchor_b);
            values.push_back(joint.min_distance);
            values.push_back(joint.max_distance);
            values.push_back(joint.enabled ? 1.f : 0.f);
            values.push_back(static_cast<float>(joint.disable_reason));
            values.push_back(joint.active ? 1.f : 0.f);
            values.push_back(joint.spring_p1);
            values.push_back(joint.spring_p2);
        }
        require(values.size() == value_count);
        env->SetFloatArrayRegion(output, 0, static_cast<jsize>(values.size()), values.data());
        if (env->ExceptionCheck()) return -1;
        if (!contacts.observed.empty()) {
            auto size = static_cast<jsize>(contacts.observed.size());
            env->SetLongArrayRegion(observed, 0, size, reinterpret_cast<const jlong*>(contacts.observed.data()));
            if (env->ExceptionCheck()) return -1;
            env->SetLongArrayRegion(touching, 0, size, reinterpret_cast<const jlong*>(contacts.touching.data()));
            if (env->ExceptionCheck()) return -1;
        }
        if (gravity_factors && !snapshot.gravity_factors.empty())
            env->SetFloatArrayRegion(gravity_factors, 0, static_cast<jsize>(snapshot.gravity_factors.size()),
                                     snapshot.gravity_factors.data());
        return contacts.sampled ? 1 : 0;
    });
}

JNIEXPORT void ENTRY(nClose)(JNIEnv*, jclass, jlong ptr) {
    delete reinterpret_cast<Installation*>(ptr);
}
}
