package dev.lodsync.client;

import net.fabricmc.api.ClientModInitializer;

public final class ClientMod implements ClientModInitializer {
    @Override public void onInitializeClient() {
        if (OptionalVoxy.supported()) ClientSession.install();
    }
}
