package dev.lodsync.server;

import java.util.Set;

/** Opt in by vanilla block, never by assuming unrecognised tint sources are colourless. */
final class VisualPalette {
    private VisualPalette() {}
    private static final Set<String> PLAIN=Set.of("ice","packed_ice","blue_ice","snow","cobblestone",
            "mossy_cobblestone","stone_bricks","bricks","obsidian","basalt","polished_basalt","coarse_dirt",
            "granite","smooth_stone","quartz_block","iron_block","gold_block","glass","note_block");
    private static final Set<String> WOODS=Set.of("oak","spruce","birch","jungle","acacia","dark_oak",
            "pale_oak","mangrove","cherry","crimson","warped");
    private static final Set<String> DYES=Set.of("white","orange","magenta","light_blue","yellow","lime",
            "pink","gray","light_gray","cyan","purple","blue","brown","green","red","black");

    static boolean plain(String state) {
        if (!state.startsWith("minecraft:") || state.contains("waterlogged=true")) return false;
        int bracket=state.indexOf('[');
        if (bracket<10) return false;
        String name=state.substring(10,bracket);
        if (FarView.opaque(state+"|") || PLAIN.contains(name)) return true;
        int suffix=name.lastIndexOf('_');
        if (suffix<0) return false;
        String prefix=name.substring(0,suffix);
        return switch (name.substring(suffix+1)) {
            case "wood","log","planks","stem","hyphae" -> WOODS.contains(prefix);
            case "terracotta","concrete","wool" -> DYES.contains(prefix);
            default -> false;
        };
    }

    static boolean omit(String block,String property) {
        if (!block.startsWith("minecraft:")) return false;
        if (block.endsWith("_leaves")) return property.equals("distance") || property.equals("persistent");
        if (block.endsWith("_sapling")) return property.equals("stage");
        return block.equals("minecraft:note_block") && (property.equals("note") || property.equals("powered"));
    }
}
