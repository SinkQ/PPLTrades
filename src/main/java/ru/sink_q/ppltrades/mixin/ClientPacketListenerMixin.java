package ru.sink_q.ppltrades.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.sink_q.ppltrades.SignSearchCommands;
import ru.sink_q.ppltrades.price.BarrelCollector;
import ru.sink_q.ppltrades.sign.BarrelMemory;

@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
    // Fabric's client-command dispatcher also injects at HEAD, with the default injection order (1000).
    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true, order = 900)
    private void ppltrades$routeSignSearch(String command, CallbackInfo ci) {
        if (SignSearchCommands.handle((ClientPacketListener) (Object) this, command)) {
            ci.cancel();
        }
    }

    @Inject(method = "sendUnattendedCommand", at = @At("HEAD"), cancellable = true, order = 900)
    private void ppltrades$routeUnattendedSignSearch(String command, Screen parent, CallbackInfo ci) {
        if (SignSearchCommands.handle((ClientPacketListener) (Object) this, command)) {
            ci.cancel();
        }
    }

    @Inject(method = "handleContainerContent", at = @At("RETURN"))
    private void ppltrades$observeContainer(ClientboundContainerSetContentPacket packet, CallbackInfo ci) {
        BarrelMemory.onContentsReceived(Minecraft.getInstance(), packet.containerId());
        BarrelCollector.onContentsReceived(Minecraft.getInstance(), packet.containerId());
    }
}
