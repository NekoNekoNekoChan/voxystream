package dev.lodsync.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.*;
import com.mojang.brigadier.context.CommandContext;
import dev.lodsync.ConfigManager;
import dev.lodsync.SyncConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

import static com.mojang.brigadier.arguments.IntegerArgumentType.*;
import static com.mojang.brigadier.arguments.StringArgumentType.*;
import static net.minecraft.commands.Commands.*;

final class AdminCommands {
    private static final String HELP="""
            /voxylod — operator commands
            Select: world <dimension> | center [x z] | spawn | radius <blocks|Nc|Nr> | shape <square|circle> | selection
            Scan: start | pause | continue (resume) | cancel | progress | quiet <0..3600 seconds> | silent
            Monitor: status [raw] | players | persist info | persist flush | persist compact-next-restart
            Config: config list [filter] | config get <key> | config set <key> <value> | config reset <key> | config reload
            Legacy: prewarm start [centerX centerZ radiusChunks] | prewarm status|pause|resume|cancel
            Help: help""";

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root=literal("voxylod").requires(hasPermission(LEVEL_GAMEMASTERS)).executes(ctx->reply(ctx,HELP));
        root.then(literal("help").executes(ctx->reply(ctx,HELP)));
        root.then(literal("status").executes(AdminCommands::status).then(literal("raw").executes(AdminCommands::status)));
        root.then(literal("players").executes(ctx->reply(ctx,SyncMod.players())));
        root.then(literal("persist")
                .then(literal("info").executes(ctx->reply(ctx,SyncMod.persistInfo())))
                .then(literal("flush").executes(ctx->reply(ctx,SyncMod.flush())))
                .then(literal("compact-next-restart").executes(ctx->edit(ctx,manager->
                        manager.set("compactStoreOnStartup","true")+" Compaction scheduled for next server restart when persistence and disk space permit."))));
        root.then(config());
        selection(root);
        tasks(root);
        dispatcher.register(root);
    }

    private static int status(CommandContext<CommandSourceStack> ctx) {
        return reply(ctx,SyncMod.status(ctx.getSource().getLevel()));
    }
    private static IntegerArgumentType coordinate() { return integer(-30000000,30000000); }
    private static void selection(LiteralArgumentBuilder<CommandSourceStack> root) {
        root.then(literal("world").then(argument("dimension",DimensionArgument.dimension()).executes(ctx->{
            SyncMod.selection.dimension=DimensionArgument.getDimension(ctx,"dimension").dimension().identifier().toString();
            return reply(ctx,SyncMod.selection.describe());
        })));
        root.then(literal("center").executes(ctx->{
            var entity=ctx.getSource().getEntity();
            if (entity==null) return fail(ctx,"Console/RCON must specify /voxylod center <x> <z> in blocks.");
            return center(ctx,entity.getBlockX(),entity.getBlockZ());
        }).then(argument("x",coordinate()).then(argument("z",coordinate()).executes(ctx->
                center(ctx,getInteger(ctx,"x"),getInteger(ctx,"z"))))));
        root.then(literal("spawn").executes(ctx->{
            ServerLevel level=selectedLevel(ctx);
            if (level==null) return fail(ctx,"Select a loaded dimension with /voxylod world <dimension>.");
            var data=level.getRespawnData();
            var pos=data.pos();
            var s=SyncMod.selection;
            s.x=pos.getX();
            s.z=pos.getZ();
            return reply(ctx,s.describe()+" (shared spawn from "+data.dimension().identifier()+")");
        }));
        root.then(literal("radius").then(argument("value",word()).suggests((ctx,b)->SharedSuggestionProvider.suggest(
                List.of("512","1024","2048","4096","128c","256c","512c","8r","16r"),b)).executes(ctx->{
            try { SyncMod.selection.blocks=Selection.parseRadius(getString(ctx,"value")); }
            catch (IllegalArgumentException bad) { return fail(ctx,bad.getMessage()); }
            return reply(ctx,SyncMod.selection.describe());
        })));
        var shape=literal("shape");
        for (var value:Selection.Shape.values()) shape.then(literal(value.name()).executes(ctx->{
            SyncMod.selection.shape=value;
            return reply(ctx,SyncMod.selection.describe());
        }));
        root.then(shape);
        root.then(literal("selection").executes(ctx->scan(ctx,false)));
        root.then(literal("start").executes(ctx->scan(ctx,true)));
    }

    private static ServerLevel selectedLevel(CommandContext<CommandSourceStack> ctx) {
        for (var level:ctx.getSource().getServer().getAllLevels())
            if (level.dimension().identifier().toString().equals(SyncMod.selection.dimension)) return level;
        return null;
    }
    private static int center(CommandContext<CommandSourceStack> ctx,int x,int z) {
        SyncMod.selection.x=x;
        SyncMod.selection.z=z;
        return reply(ctx,SyncMod.selection.describe());
    }

    private static int scan(CommandContext<CommandSourceStack> ctx,boolean start) {
        var level=selectedLevel(ctx);
        if (level==null) return fail(ctx,"Select a loaded dimension with /voxylod world <dimension>.");
        var server=ctx.getSource().getServer();
        var selection=SyncMod.selection;
        var description=selection.describe();
        var scope=selection.scope();
        CompletableFuture<Integer> result;
        if (start) {
            if (SyncMod.prewarm==null) return fail(ctx,"Prewarm requires an available persistent store.");
            try { result=SyncMod.prewarm.start(selection.dimension,scope); }
            catch (IllegalArgumentException bad) { return fail(ctx,bad.getMessage()); }
        } else {
            var dir=DimensionType.getStorageFolder(level.dimension(),server.getWorldPath(LevelResource.ROOT)).resolve("region");
            result=selection.preview(dir);
        }
        // RCON closes its response buffer when the command returns. A repeat query can read the count.
        String label=(start?"Started ":"Selection ")+description+" regions=";
        if (result.isDone() && !result.isCompletedExceptionally()) return reply(ctx,label+result.resultNow());
        reply(ctx,label+"counting (check /voxylod "+(start?"progress":"selection")+")");
        result.whenCompleteAsync((n,error)->{
            if (selection!=SyncMod.selection || result.isCancelled()) return;
            if (error==null) reply(ctx,label+n);
            else fail(ctx,"Region scan failed: "+error.getMessage());
        },server);
        return 1;
    }

    private static void tasks(LiteralArgumentBuilder<CommandSourceStack> root) {
        var legacy=literal("prewarm");
        for (String cmd:List.of("status","pause","resume","cancel"))
            legacy.then(literal(cmd).executes(ctx->control(ctx,cmd,null)));
        legacy.then(literal("start").executes(ctx->control(ctx,"start",Prewarm.Scope.configured(SyncConfig.get())))
                .then(argument("centerX",coordinate()).then(argument("centerZ",coordinate())
                .then(argument("radiusChunks",integer(1,8192)).executes(ctx->control(ctx,"start",
                        new Prewarm.Scope(getInteger(ctx,"centerX"),getInteger(ctx,"centerZ"),getInteger(ctx,"radiusChunks"),true)))))));
        root.then(legacy);
        for (String cmd:List.of("pause","continue","resume","cancel","progress","silent"))
            root.then(literal(cmd).executes(ctx->control(ctx,cmd.equals("continue")?"resume":cmd,null)));
        root.then(literal("quiet").then(argument("seconds",integer(0,3600)).executes(ctx->control(ctx,"quiet",null))));
    }
    private static int control(CommandContext<CommandSourceStack> ctx,String cmd,Prewarm.Scope scope) {
        var job=SyncMod.prewarm;
        if (job==null) return reply(ctx,"Prewarm unavailable, check persistence and prewarmDimension");
        if (scope!=null) {
            try { job.start(scope); }
            catch (IllegalArgumentException bad) { return fail(ctx,bad.getMessage()); }
        }
        return reply(ctx,switch (cmd) {
            case "progress" -> job.progress();
            case "quiet" -> job.quiet(getInteger(ctx,"seconds"));
            case "silent" -> job.toggleSilent();
            default -> job.command(cmd)+" mspt="+job.mspt;
        });
    }

    private static RequiredArgumentBuilder<CommandSourceStack,String> key() {
        return argument("key",word()).suggests((ctx,b)->SharedSuggestionProvider.suggest(ConfigManager.options().keySet(),b));
    }
    private static LiteralArgumentBuilder<CommandSourceStack> config() {
        var root=literal("config");
        root.then(literal("list").executes(ctx->reply(ctx,SyncConfig.manager().list("")))
                .then(argument("filter",word()).suggests((ctx,b)->SharedSuggestionProvider.suggest(
                        List.of("prewarm","surface","persist","playerFollow","live","max","min","workers"),b))
                        .executes(ctx->reply(ctx,SyncConfig.manager().list(getString(ctx,"filter"))))));
        root.then(literal("get").then(key().executes(ctx->{
            try { return reply(ctx,SyncConfig.manager().get(getString(ctx,"key"))); }
            catch (IllegalArgumentException bad) { return fail(ctx,bad.getMessage()); }
        })));
        root.then(literal("set").then(key().then(argument("value",greedyString()).suggests((ctx,b)->{
            var o=ConfigManager.options().get(getString(ctx,"key"));
            if (o==null) return b.buildFuture();
            if (o.name().equals("prewarmDimension"))
                return SharedSuggestionProvider.suggest(ctx.getSource().levels().stream().map(k->k.identifier().toString()),b);
            return SharedSuggestionProvider.suggest(o.choices().isEmpty()?List.of(o.initial().toString()):o.choices(),b);
        }).executes(ctx->edit(ctx,m->m.set(getString(ctx,"key"),getString(ctx,"value")))))));
        root.then(literal("reset").then(key().executes(ctx->edit(ctx,m->m.reset(getString(ctx,"key"))))));
        root.then(literal("reload").executes(ctx->edit(ctx,ConfigManager::reload)));
        return root;
    }
    @FunctionalInterface private interface Edit { String run(ConfigManager manager) throws IOException; }
    private static int edit(CommandContext<CommandSourceStack> ctx,Edit edit) {
        var before=SyncConfig.get();
        String message;
        try { message=edit.run(SyncConfig.manager()); }
        catch (IOException | IllegalArgumentException | com.google.gson.JsonParseException e) {
            return fail(ctx,"Config unchanged. "+e.getMessage());
        }
        SyncMod.changed(before);
        var live=SyncConfig.get();
        if ((!before.prewarmDimension.equals(live.prewarmDimension) ||
                !before.autoPrewarmEnabled && live.autoPrewarmEnabled) && ctx.getSource().getServer()!=null &&
                ctx.getSource().levels().stream().noneMatch(k->k.identifier().toString().equals(live.prewarmDimension)))
            message+=" Auto/follow inactive: dimension "+live.prewarmDimension+" is not loaded.";
        return reply(ctx,message);
    }
    private static int reply(CommandContext<CommandSourceStack> ctx,String message) {
        ctx.getSource().sendSuccess(()->Component.literal(message),false);
        return 1;
    }
    private static int fail(CommandContext<CommandSourceStack> ctx,String message) {
        ctx.getSource().sendFailure(Component.literal(message));
        return 0;
    }
}
