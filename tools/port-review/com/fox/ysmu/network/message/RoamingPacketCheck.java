package com.fox.ysmu.network.message;

import java.util.Map;
import java.util.UUID;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.eep.ExtendedRoamingVariables;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.Unpooled;

public final class RoamingPacketCheck {
    private RoamingPacketCheck() {}

    public static void run(Map<String, Double> initial) {
        var model = new ResourceLocation("ysmu", "sync");
        var texture = new ResourceLocation("ysmu", "sync/skin");
        var bytes = Unpooled.buffer();
        try {
            var sent = new SetModelAndTexture(model, texture, 5L, initial);
            sent.toBytes(bytes);
            var received = new SetModelAndTexture();
            received.fromBytes(bytes);
            require(received.isParsed() && received.initialRoaming().equals(initial), "selection and dictionary");
            bytes.clear();
            sent.toBytes(bytes);
            bytes.writerIndex(bytes.writerIndex() - 1);
            received.fromBytes(bytes);
            require(!received.isParsed() && received.initialRoaming().isEmpty(), "truncated selection");
            bytes.clear();
            bytes.writeShort(2);
            for (int i = 0; i < 2; i++) {
                ByteBufUtils.writeUTF8String(bytes, "same");
                bytes.writeFloat(i);
            }
            require(RoamingPacket.read(bytes) == null, "duplicate names");
            bytes.clear();
            bytes.writeShort(1);
            ByteBufUtils.writeUTF8String(bytes, "a");
            bytes.writeFloat(Float.NaN);
            require(RoamingPacket.read(bytes) == null, "invalid float");
            bytes.clear();
            bytes.writeShort(1).writeByte(1).writeByte(0xc0).writeFloat(1.0F);
            require(RoamingPacket.read(bytes) == null, "malformed UTF-8");
            var dictionary = Map.of("a", 0.0F, "b", 1.0F);
            require(C2SRoamingChanges.matchesDictionary(5L, dictionary, Map.of("a", 2.0), false),
                "known delta name");
            require(!C2SRoamingChanges.matchesDictionary(5L, dictionary, Map.of("unknown", 2.0), false),
                "unknown delta name rejected");
            require(!C2SRoamingChanges.matchesDictionary(5L, dictionary, Map.of("a", 2.0), true),
                "partial replacement rejected");
            var subject = UUID.randomUUID();
            var changes = new C2SRoamingChanges();
            for (boolean full : new boolean[] { false, true }) {
                bytes.clear();
                C2SRoamingChanges.of(32, full, Map.of("a", 2.0)).forIntent(0L).toBytes(bytes);
                changes.fromBytes(bytes);
                require(!changes.isParsed() && changes.getChanges().isEmpty(), "assignment cannot report changes");
                require(!C2SRoamingChanges.matchesDictionary(0L, dictionary, Map.of("a", 2.0, "b", 1.0), full),
                    "assignment has no dictionary");
            }
            var store = new ExtendedRoamingVariables();
            store.replace(32, dictionary);
            var assignment = S2CRoamingState.fullProjection(subject, 32, 0L, store);
            require(assignment.isFull() && assignment.getValues().isEmpty(), "assignment hides old projection");
            var producer = S2CRoamingState.fullProjection(subject, 32, 4L, store);
            require(producer.getIntentId() == 4L && producer.getValues().equals(Map.of("a", 0.0, "b", 1.0)),
                "producer publishes the current projection");
            S2CRoamingState.acceptFullBaseline(subject, 32, 4L);
            require(S2CRoamingState.hasFullBaseline(subject, 32, 4L)
                && !S2CRoamingState.hasFullBaseline(subject, 32, 5L)
                && !S2CRoamingState.hasFullBaseline(subject, 33, 4L), "baseline belongs to one intent and model");
            S2CRoamingState.forgetBaseline(subject);
            require(!S2CRoamingState.hasFullBaseline(subject, 32, 4L), "disconnect retires baseline");
            System.out.println("ROAMING_PACKET_RESULT checks=16 fail=0");
        } finally {
            bytes.release();
        }
    }

    private static void require(boolean valid, String label) {
        if (!valid) throw new AssertionError(label);
    }
}
