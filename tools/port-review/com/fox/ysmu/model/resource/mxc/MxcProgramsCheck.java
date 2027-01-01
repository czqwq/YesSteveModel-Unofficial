package com.fox.ysmu.model.resource.mxc;

import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.field;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.integer;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.join;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.scalar;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.text;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.fox.ysmu.api.molang.MolangNames;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.SyncPlayerUpdates;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.PortablePrograms;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramNode.AccessForm;
import dev.semaweave.program.ProgramNode.SymbolDomain;
import dev.semaweave.program.ProgramNode.SymbolRef;

/** End-to-end V1 programs in 0.1.2 containers, including cases where projection to text loses symbol identity. */
final class MxcProgramsCheck {

    private static final byte[] EMPTY = new byte[0];

    record Programs(byte[] player, byte[] projectile, byte[] strings, byte[] settings, byte[] physics,
        List<String> projectileFields) {}

    private MxcProgramsCheck() {}

    static void run(RawYsmModel raw, byte[] skin, byte[] arrow) throws Exception {
        checkCodec();
        var fields = new TreeSet<>(List.of("callable", "sync", "option"));
        var shared = functions();
        var settings = actionOnlyRadio();
        var physics = PlayerPhysics.parse("physics.json",
            "{\"gravity\":[0,\"r.lift\",0]}".getBytes(StandardCharsets.UTF_8), raw.mainEntity.mainModel).encode();
        var main = new ProgramNode.Member(roaming("structured"), "part");
        byte[] clip = join(text(1, "test"), field(4, field(2, program(main))),
            field(5, join(text(1, "root"), field(2, frame()))),
            field(6, field(1, program(roaming("timeline")))));
        byte[] player = join(animation("extra", clip), arm("private_arm"), controller());
        byte[] shot = animation("extra", join(text(1, "flight"), field(4, field(2, program(roaming("flight"))))));
        var projectile = new TreeSet<>(fields);
        projectile.add("flight");
        var programs = new Programs(player, shot, shared, settings, physics, List.copyOf(projectile));
        fields.addAll(List.of("lift", "structured", "pre", "post", "timeline", "clip", "condition", "entry", "exit"));
        var expected = List.copyOf(fields);
        var imported = MxcModelReader.read(PortReviewCheck.programs(raw, skin, arrow, expected, programs));
        check(imported.properties.hasRoamingDeclaration && imported.properties.roamingFields.equals(expected),
            "MAIN program closure");
        var button = imported.properties.extraAnimationButtons.get(0);
        check("tick".equals(button.sound) && button.forms.get(0).defaultValue.isEmpty(),
            "sound and label-only radio");
        check(imported.functionFiles.containsKey("@unknown"), "structurally valid rejected event preserved");
        verifyTransport(imported, expected);
        var missing = new Programs(player, shot, shared, settings, physics, List.of("callable", "option", "sync"));
        rejected(() -> MxcModelReader.read(PortReviewCheck.programs(raw, skin, arrow, expected, missing)),
            "replacement target missing a field");
        var invalidArm = new Programs(arm("x".repeat(33)), EMPTY, EMPTY, EMPTY, EMPTY, List.of());
        rejected(() -> MxcModelReader.read(PortReviewCheck.programs(raw, skin, arrow, List.of(), invalidArm)),
            "invalid first-person field");

        // This is an ordinary instance slot named 'roaming' with a member. Its legacy text becomes
        // v.roaming.phantom, so reparsing the text would invent a persistent field.
        var ordinary = new ProgramNode.Member(read(SymbolDomain.INSTANCE, "roaming"), "phantom");
        var empty = onlyBlend(program(ordinary));
        var emptyModel = MxcModelReader.read(PortReviewCheck.programs(raw, skin, arrow, List.of(), empty));
        verifyTransport(emptyModel, List.of());

        var wide = new TreeSet<String>();
        var roots = new ArrayList<ProgramNode>();
        for (int i = 0; i < 145; ++i) {
            String name = "field" + i;
            wide.add(name);
            roots.add(roaming(name));
        }
        var many = onlyBlend(program(new ProgramNode.Block(roots)));
        var manyModel = MxcModelReader.read(PortReviewCheck.programs(raw, skin, arrow, List.copyOf(wide), many));
        check(manyModel.properties.roamingFields.size() == 145, "local declarations beyond network patch budget");
        verifyTransport(manyModel, List.copyOf(wide));
        try (var payload = YSMBinarySerializer.serialize(manyModel, 32, true)) {
            byte[] malformed = payload.toArray();
            int flags = SyncPlayerUpdates.flags(malformed);
            malformed[SyncPlayerUpdates.SIZE + Integer.BYTES] = 33;
            try {
                SyncPlayerUpdates.apply(new RawYsmModel(), flags, malformed);
                throw new AssertionError("invalid synchronous field length accepted");
            } catch (IllegalArgumentException expectedFailure) {
                check(expectedFailure.getMessage().contains("roaming"), "malformed declaration rejected");
            }
        }
        System.out.println("MXC_PROGRAM_RESULT source=pass player=pass replacement=pass physics=pass empty=pass wide=145");
    }

    private static void checkCodec() throws Exception {
        var fields = new HashSet<String>();
        var call = new ProgramNode.Symbol(new SymbolRef(SymbolDomain.USER_FUNCTION, "ysm.user-function:sample"),
            AccessForm.INVOKE, List.of(roaming("input")));
        String projected = PortableMolang.source(MixelMessage.read(program(call)), fields);
        check("fn.sample(v.roaming.input)".equals(projected) && fields.equals(Set.of("input")),
            "user function namespace and nested argument");
        var math = new ProgramNode.Math(ProgramNode.MathOperator.CLAMP, List.of(roaming("limit"),
            ProgramNode.F32.of(0), ProgramNode.F32.of(1)));
        check(PortableMolang.source(MixelMessage.read(program(math)), fields).startsWith("math.clamp("),
            "math operator mapping");
        var literal = new ProgramNode.StringLiteral("v.roaming.unused");
        PortableMolang.source(MixelMessage.read(program(literal)), fields);
        check(fields.equals(Set.of("input", "limit")), "text never declares slots");
        var context = new ProgramNode.WithContext(read(SymbolDomain.EXTERNAL, "ysm.context:target"),
            roaming("inside"));
        String scoped = PortableMolang.source(MixelMessage.read(program(context)), fields);
        check(scoped.equals("(context.target->v.roaming.inside)") && fields.contains("inside"),
            "context subject and scoped field");
        var args = read(SymbolDomain.LOCAL, "args");
        var indexed = new ProgramNode.Index(args, ProgramNode.F32.of(0));
        check(PortableMolang.function(MixelMessage.read(program(indexed)), fields, "@sync").startsWith("args["),
            "sync indexed access");
        rejected(() -> PortableMolang.function(MixelMessage.read(program(args)), fields, "@sync"),
            "sync list escape");
        var assignment = new ProgramNode.Assignment(new ProgramNode.Index(args, ProgramNode.F32.of(0)),
            ProgramNode.F32.of(1));
        rejected(() -> PortableMolang.function(MixelMessage.read(program(assignment)), fields, "@player_update"),
            "event args immutable");
        check("r.legacy".equals(PortableMolang.source(MixelMessage.read(text(3, "r.legacy")))),
            "legacy source envelope");
        rejected(() -> PortableMolang.source(MixelMessage.read(text(3, "r.legacy")), fields),
            "current schema requires bytecode");
        rejected(() -> PortableMolang.function(MixelMessage.read(field(2, new byte[] { 1, 127 })), fields, "@unknown"),
            "unrecognized event still validates syntax");
    }

    private static Programs onlyBlend(byte[] program) throws IOException {
        return new Programs(animation("extra", join(text(1, "only"), field(4, field(2, program)))),
            EMPTY, EMPTY, EMPTY, EMPTY, List.of());
    }

    private static void verifyTransport(RawYsmModel raw, List<String> expected) throws Exception {
        try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
            var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            var synced = reader.deserializeKeepOpen();
            reader.parseYSMFooter(synced);
            check(synced.properties.hasRoamingDeclaration && synced.properties.roamingFields.equals(expected),
                "binary declaration");
            var data = RawYsmModelAdapter.toLegacyModelData(synced, "program_fixture");
            var values = ModelIdentities.catalogDeclarations(data).values();
            check(values.hasRoamingDeclaration && values.roamingFields.equals(expected), "catalog declaration");
        }
    }

    private static byte[] arm(String fieldName) throws Exception {
        return animation("fp_arm", join(text(1, "hand"), field(4, field(2, program(roaming(fieldName))))));
    }

    private static byte[] animation(String name, byte[] clip) throws IOException {
        return field(2, join(text(1, name), field(2, field(1, clip))));
    }

    private static byte[] frame() throws Exception {
        byte[] zero = scalar(1, 0);
        return join(field(3, field(2, program(roaming("pre")))), field(3, zero), field(3, zero),
            field(4, zero), field(4, field(2, program(roaming("post")))), field(4, zero));
    }

    private static byte[] controller() throws Exception {
        byte[] state = join(text(1, "default"),
            field(2, join(text(1, "idle"), field(2, program(roaming("clip"))))),
            field(3, join(text(1, "default"), field(2, program(roaming("condition"))))),
            field(4, program(roaming("entry"))), field(5, program(roaming("exit"))));
        return field(3, join(text(1, "main"), field(2, field(1,
            join(text(1, "player.main"), text(2, "default"), field(3, state))))));
    }

    private static byte[] functions() throws Exception {
        return join(field(1, join(text(1, "@unknown"), field(2, program(roaming("excluded"))))),
            field(1, join(text(1, "call@unknown"), field(2, program(roaming("callable"))))),
            field(1, join(text(1, "@SYNC"), field(2, program(roaming("sync"))))));
    }

    private static byte[] actionOnlyRadio() throws Exception {
        byte[] form = join(text(1, "radio"), field(4, program(ProgramNode.F32.of(0))),
            field(8, join(text(1, "choose"), field(2, program(roaming("option"))))),
            field(9, program(new ProgramNode.Control(ProgramNode.ControlOperator.RETURN, Optional.empty()))));
        return field(2, join(text(1, "options"), text(2, "Options"), text(3, "tick"), field(4, form)));
    }

    private static ProgramNode roaming(String name) {
        return read(SymbolDomain.INSTANCE, MolangNames.roamingSlot(name));
    }

    private static ProgramNode read(SymbolDomain domain, String name) {
        return new ProgramNode.Symbol(new SymbolRef(domain, name), AccessForm.READ, List.of());
    }

    private static byte[] program(ProgramNode root) throws Exception {
        var result = PortableProgramCodecs.v1().encode(PortablePrograms.ofRoots(List.of(root)));
        return join(integer(1, result.formatId()), field(2, result.payload().toByteArray()));
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("MXC programs " + label);
    }

    private interface Checked {
        void run() throws Exception;
    }

    private static void rejected(Checked action, String label) throws Exception {
        try {
            action.run();
            throw new AssertionError("accepted " + label);
        } catch (IOException expected) {
            // Expected admission failure.
        }
    }
}
