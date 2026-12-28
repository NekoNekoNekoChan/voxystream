package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import java.util.*;

/** Server-thread scheduler. Credits are entitlements, never permission to overdraw the real bucket. */
final class Outbound {
    private int cursor;
    private double tokens;
    private long last;
    private boolean started;
    private Subscription reserved;

    void tick(List<Subscription> clients,long now) {
        var cfg=SyncConfig.get();
        double earned=started?Math.max(0,now-last)*1e-9*cfg.globalBytesPerSecond:cfg.globalBurstBytes;
        started=true;
        last=now;
        tokens=Math.min(cfg.globalBurstBytes,tokens+earned);
        int n=clients.size(),weight=0;
        double outstanding=0;
        for (var sub:clients) {
            sub.refill(now);
            sub.weight=sub.weight();
            if (sub.weight==0) continue;
            weight+=sub.weight;
            outstanding+=sub.credit;
        }
        if (reserved!=null && (reserved.weight==0 || !clients.contains(reserved))) reserved=null;
        if (n==0) return;
        int first=cursor%n;
        cursor=(first+1)%n;
        if (weight==0) return;
        // Carry fractional deficits across ticks. Even a share smaller than a header makes progress.
        double slice=Math.max(earned,tokens-outstanding)/weight;
        for (var sub:clients) if (sub.weight>0)
            sub.credit=Math.min(Math.min(cfg.burstBytes,cfg.globalBurstBytes),sub.credit+slice*sub.weight);
        var priority=reserved;
        reserved=null;
        if (priority!=null) visit(priority);
        for (int pass=2;pass>=1;pass--) for (int i=0;i<n;i++) {
            var sub=clients.get((first+i)%n);
            if (sub!=priority && sub.weight==pass) visit(sub);
        }
    }

    private void visit(Subscription sub) {
        // Only reserve when a verified frame has earned its full share. Release on a
        // failed write, cache miss, policy change or disconnect. Small packets cannot
        // repeatedly take the last bytes needed by an indivisible frame.
        int available=(int)tokens-(reserved==null?0:reserved.shortfall);
        if (available<=0) return;
        long before=sub.sent;
        sub.transmit(available);
        long cost=sub.sent-before;
        tokens-=cost;
        sub.credit-=cost;
        if (reserved==null && sub.shortfall>0) reserved=sub;
    }

    static String limits() {
        var c=SyncConfig.get();
        return "globalBytesPerSecond="+c.globalBytesPerSecond+" globalBurstBytes="+c.globalBurstBytes+
                " bytesPerSecond="+c.bytesPerSecond+" burstBytes="+c.burstBytes;
    }
}
