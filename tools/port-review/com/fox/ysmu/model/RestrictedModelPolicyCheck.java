package com.fox.ysmu.model;

import java.util.List;

import com.fox.ysmu.model.catalog.CatalogGlob;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.RestrictedModelPolicy;

/** Source-backed table from upstream CatalogGlobTest and RestrictedModelPolicyTest. */
public final class RestrictedModelPolicyCheck {
    private static int passed;

    public static void main(String[] args) {
        check(CatalogGlob.matches("pack/*", "pack/sub/a.mxc"), "wildcard crosses slash");
        check(!CatalogGlob.matches("Pack/*", "pack/a.mxc"), "matching is case sensitive");
        check(CatalogGlob.matches("model-?", "model-猫"), "question mark matches one code point");
        check(!CatalogGlob.matches("??", "😀"), "question mark counts code points");
        check(CatalogGlob.matches("(a)+$^", "(a)+$^"), "literal metacharacters");
        check(!CatalogGlob.matches("a?b", "a/xb"), "question mark does not cross slash");

        var policy = RestrictedModelPolicy.parse(List.of("path:global:pack/*", "id:Author/*"));
        check(policy.restricted("global:pack/x.mxc", ModelId.parse("Other/m@1.0.0")), "path rule");
        check(policy.restricted("local:other", ModelId.parse("Author/m@1.0.0+pc")), "identity rule");
        check(!policy.restricted("local:other", ModelId.parse("author/m@1.0.0+pc")), "identity case");
        check(!policy.restricted(null, ModelId.parse("Other/m")), "missing path");
        for (Object bad : List.of("wrong", 7, List.of("path:"), List.of("id:"), List.of("Path:*"))) {
            try {
                RestrictedModelPolicy.parse(bad);
                throw new AssertionError("invalid policy accepted: " + bad);
            } catch (IllegalArgumentException expected) {
                passed++;
            }
        }
        System.out.println("RESTRICTED_POLICY_RESULT pass=" + passed + " fail=0");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
