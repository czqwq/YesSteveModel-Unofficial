package com.fox.ysmu.mixin.client;

import net.minecraft.client.audio.SoundManager;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.client.audio.YSMSoundManager;

/** MinecraftAudioHost.java:30-41 submits model audio to the host. 1.7 direct streams bypass playingSounds. */
@Mixin(SoundManager.class)
public abstract class MixinSoundManager {

    @Inject(method = "pauseAllSounds", at = @At("RETURN"))
    private void ysmu$pauseDirectSounds(CallbackInfo ci) {
        YSMSoundManager.setDirectSoundsPaused(true);
    }

    @Inject(method = "resumeAllSounds", at = @At("RETURN"))
    private void ysmu$resumeDirectSounds(CallbackInfo ci) {
        YSMSoundManager.setDirectSoundsPaused(false);
    }

    @Inject(method = "stopAllSounds", at = @At("RETURN"))
    private void ysmu$stopDirectSounds(CallbackInfo ci) {
        YSMSoundManager.stopDirectSounds();
    }
}
