package nan;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import nan.mixin.ConnectionAccessor;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

/** A connection that goes nowhere. Every packet is dropped. */
public class FakeConnection extends Connection {
    public FakeConnection() {
        super(PacketFlow.SERVERBOUND);
        ((ConnectionAccessor) (Object) this).nan$setChannel(new EmbeddedChannel());
    }

    @Override public void setReadOnly() {}
    @Override public void handleDisconnection() {}
    @Override public void setListenerForServerboundHandshake(PacketListener listener) {}
    @Override public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> info, T listener) {}
    @Override public boolean isConnected() { return true; }

    @Override public void send(Packet<?> packet) {}
    public void send(Packet<?> packet, ChannelFutureListener listener) {}
    public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {}
}
