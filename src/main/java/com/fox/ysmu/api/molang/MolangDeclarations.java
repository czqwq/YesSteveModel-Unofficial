package com.fox.ysmu.api.molang;

import java.net.URL;
import java.util.Objects;

import com.fox.ysmu.api.internal.MolangDeclarationBootstrap;
import com.fox.ysmu.expression.host.MolangExtensions;

/** Manual startup admission without loading an implementation or subject class. */
public final class MolangDeclarations {

    private MolangDeclarations() {}

    /**
     * Submit the generated resource identity, its exact origin and an independent precheck result. Submit once before
     * client host startup. Rejection remains class-local; late submission fails.
     */
    public static void submit(String resource, URL origin, boolean compatible, String detail) {
        if (!resource.startsWith(DeclarationSchema.RESOURCE_ROOT) || !resource.endsWith(".bin"))
            throw new IllegalArgumentException("expected a generated Molang resource identity");
        MolangDeclarationBootstrap.submit(
            new MolangExtensions.Submission(
                resource,
                Objects.requireNonNull(origin),
                compatible,
                Objects.requireNonNull(detail)));
    }
}
