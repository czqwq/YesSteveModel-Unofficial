package com.fox.ysmu.api.molang;

import net.minecraft.entity.Entity;

/** Borrowed only for the synchronous provider call. */
public interface MolangContextView<E extends Entity> {

    E subject();

    MolangInputs inputs();

    SubjectSampleView subjectSample();
}
