package dev.nimbusclouds.client;

import com.mojang.brigadier.Command;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.config.NimbusConfigScreen;
import dev.nimbusclouds.client.render.NimbusPipelines;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.Minecraft;

public final class NimbusCloudsClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		NimbusConfig.load();
		NimbusPipelines.init();

		// /nimbusclouds opens the settings screen, for players without Mod Menu.
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> dispatcher.register(
			ClientCommands.literal("nimbusclouds").executes(ctx -> {
				Minecraft minecraft = ctx.getSource().getClient();
				// Run after the chat screen has closed, or it would replace our screen.
				minecraft.execute(() -> minecraft.gui.setScreen(new NimbusConfigScreen(null)));
				return Command.SINGLE_SUCCESS;
			})
		));
	}
}
