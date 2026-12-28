package dev.lodsync.server;

import dev.lodsync.Packet;

/** One slot per connection. Keep the latest challenge because v2 clients send HELLO only once. */
final class Handshake {
    private Packet pending;
    private long next;
    void offer(Packet hello) { pending=hello; }
    Packet poll(long now,Subscription current,String dimension) {
        if (pending==null) return null;
        if (!pending.dimension().equals(dimension) || current!=null && current.challenge==pending.challenge()) {
            pending=null;
            return null;
        }
        if (next!=0 && now-next<0) return null;
        var result=pending;
        pending=null;
        next=now+2_000_000_000L;
        return result;
    }
}
