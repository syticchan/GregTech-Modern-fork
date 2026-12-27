package com.gregtechceu.gtceu.common.network.packets;

import com.gregtechceu.gtceu.client.renderer.OutputChainRenderer;
import com.gregtechceu.gtceu.common.network.GTNetwork;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;

import org.jetbrains.annotations.Nullable;

/**
 * Tells the client which machine the output chain overlay should start from. A null start clears the overlay.
 */
public class SPacketShowOutputChain implements GTNetwork.INetPacket {

    private final @Nullable BlockPos start;

    public SPacketShowOutputChain(@Nullable BlockPos start) {
        this.start = start;
    }

    public SPacketShowOutputChain(FriendlyByteBuf buf) {
        this.start = buf.readBoolean() ? buf.readBlockPos() : null;
    }

    @Override
    public void encode(FriendlyByteBuf buf) {
        buf.writeBoolean(start != null);
        if (start != null) buf.writeBlockPos(start);
    }

    @Override
    public void execute(NetworkEvent.Context context) {
        if (context.getDirection() == NetworkDirection.PLAY_TO_CLIENT) {
            OutputChainRenderer.INSTANCE.setStart(start);
        }
    }
}
