package dev.lodsync.server;

import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import java.util.*;

/** Breadth first. Reserve complete groups, so hitting a budget always leaves a drawable parent. */
final class StreamPlan {
    private StreamPlan() {}

    static Comparator<SectionKey> priority(int x,int z,float yaw) {
        double heading=Math.toRadians(yaw), fx=-Math.sin(heading),fz=Math.cos(heading);
        return Comparator.comparingInt(SectionKey::level).reversed()
                .thenComparingDouble(k->{
                    int dx=((k.x()*2+1)<<k.level())-x,dz=((k.z()*2+1)<<k.level())-z;
                    double distance=Math.hypot(dx,dz);
                    // Bias by at most one half-section. Turning cannot starve nearer terrain.
                    return distance-(dx*fx+dz*fz)/Math.max(1,distance)*(1<<k.level());
                }).thenComparingLong(k->Rings.spiral(k,x,z)).thenComparingInt(SectionKey::y);
    }

    static Map<SectionKey,Entry> build(int x,int z,float yaw,long tick,int vanilla,int radius,
                                       int anchor,int capacity,Set<SectionKey> roots,
                                       Map<SectionKey,LodStore.Meta> cache,Map<SectionKey,Rings> rings) {
        var plan=new LinkedHashMap<SectionKey,Entry>();
        if (radius<=vanilla) return plan;
        var priority=priority(x,z,yaw);
        var band=new ArrayList<SectionKey>();
        for (var k:roots) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            if (Rings.distance(k,x,z,false)<=radius && Rings.distance(k,x,z,true)>vanilla) band.add(k);
        }
        int available=capacity-band.size();
        while (!band.isEmpty()) {
            band.sort(priority);
            var next=new ArrayList<SectionKey>();
            for (var k:band) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                if (plan.size()>=capacity) break;
                var m=cache.get(k);
                if (m==null) continue;
                Map<Integer,UUID> children=Map.of();
                if (k.level()>1 && m.visible()!=0 && Integer.bitCount(m.visible())<=available &&
                        Rings.distance(k,x,z,true)>vanilla && rings.computeIfAbsent(k,
                        key->new Rings(vanilla,radius,anchor)).refine(k.level(),Rings.distance(k,x,z,false),tick)) {
                    children=children(k,m.visible(),cache);
                    available-=children.size();
                    for (int slot:children.keySet()) next.add(k.child(slot));
                }
                plan.put(k,new Entry(k,m.hash(),m.visible(),m.empty(),children,null));
            }
            band=next;
        }
        return plan;
    }

    private static Map<Integer,UUID> children(SectionKey k,int mask,Map<SectionKey,LodStore.Meta> cache) {
        var group=new HashMap<Integer,UUID>();
        for (int slot=0;slot<8;slot++) if ((mask & 1<<slot)!=0) {
            var child=cache.get(k.child(slot));
            if (child==null || child.visible()==0) return Map.of();
            group.put(slot,child.hash());
        }
        return Map.copyOf(group);
    }
}
