package com.fox.ysmu.model.resource;

import java.util.ArrayList;
import java.util.List;

import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceFailure;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceLocation;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;

/** Exercise the shaded portable codec with no development Semaweave or Janino on the class path. */
public final class PackagedMolangCheck {

    public static void main(String[] args) throws Exception {
        var frontend = new MolangFrontend();
        var location = new SourceLocation("animation/main");
        var result = frontend.compile("query.health + 1", SourceMode.EXPRESSION, location);
        if (result.statistics().payloadBytes() == 0 || result.referencedSymbols().isEmpty()) {
            throw new AssertionError("Empty portable expression");
        }
        var diagnostics = new ArrayList<SourceFailure>();
        frontend.compileModelInstructions(List.of("v.test = 1;", "v.test = ;"), location, diagnostics::add);
        if (diagnostics.size() != 1 || diagnostics.get(0).segmentIndex() != 1
            || !location.equals(diagnostics.get(0).location())) {
            throw new AssertionError("Incorrect segment diagnostic " + diagnostics);
        }
        var debug = frontend.compile("query.debug_output('health', query.health);", SourceMode.INSTRUCTION, location);
        if (debug.statistics().payloadBytes() == 0) throw new AssertionError("Empty debug instruction");
        System.out.println("PACKAGED_MOLANG_RESULT pass=3 fail=0 jar="
            + MolangFrontend.class.getProtectionDomain().getCodeSource().getLocation());
    }
}
