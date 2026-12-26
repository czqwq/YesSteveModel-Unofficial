package com.fox.ysmu.mixin.client;

import net.minecraft.entity.Entity;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.fox.ysmu.expression.host.SubjectSample;
import com.fox.ysmu.expression.host.SubjectSampleAccess;

@Mixin(Entity.class)
public abstract class EntitySubjectSampleMixin implements SubjectSampleAccess {

    @Unique
    private volatile SubjectSample ysm$completedSubjectSample = SubjectSample.MISSING;

    public final SubjectSample ysm$subjectSample() {
        return ysm$completedSubjectSample;
    }

    public final void ysm$subjectSample(SubjectSample sample) {
        ysm$completedSubjectSample = sample;
    }
}
