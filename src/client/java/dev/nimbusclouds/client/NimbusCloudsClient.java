package dev.nimbusclouds.client;

import com.mojang.brigadier.Command;
import dev.nimbusclouds.client.climate.AridityMap;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.config.NimbusConfigScreen;
import dev.nimbusclouds.client.compat.DistantHorizonsCompat;
import dev.nimbusclouds.client.compat.DistantHorizonsShadows;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import dev.nimbusclouds.client.render.NimbusPipelines;
import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import dev.nimbusclouds.client.weather.LocalWeather;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.Minecraft;

public final class NimbusCloudsClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		NimbusConfig.load();
		NimbusPipelines.init();
		// Clouds read terrain heights from what the client has loaded (see TerrainHeightCache).
		ClientChunkEvents.CHUNK_LOAD.register(TerrainHeightCache.INSTANCE::onChunkLoad);
		ClientTickEvents.END_CLIENT_TICK.register(TerrainHeightCache.INSTANCE::onEndTick);
		// ...and, in singleplayer, from the generator (or Sprez's Far View) where nothing is loaded (see GroundMap).
		ClientTickEvents.END_CLIENT_TICK.register(dev.nimbusclouds.client.terrain.GroundMap.INSTANCE::onEndTick);
		// Clouds thin out over dry biomes (see AridityMap).
		ClientChunkEvents.CHUNK_LOAD.register(AridityMap.INSTANCE::onChunkLoad);
		ClientTickEvents.END_CLIENT_TICK.register(AridityMap.INSTANCE::onEndTick);
		ClientTickEvents.END_CLIENT_TICK.register(minecraft -> DistantHorizonsCompat.update(NimbusCloudRenderer.enabled()));
		ClientTickEvents.END_CLIENT_TICK.register(LocalWeather::tick);
		// The weather changes at its own pace on screen (see WeatherTransition).
		ClientTickEvents.END_CLIENT_TICK.register(dev.nimbusclouds.client.weather.WeatherTransition::tick);
		// Lightning inside the clouds, and thunder at the speed of sound (see Lightning).
		ClientTickEvents.END_CLIENT_TICK.register(dev.nimbusclouds.client.weather.Lightning::tick);
		ClientTickEvents.END_CLIENT_TICK.register(dev.nimbusclouds.client.weather.DistantRainSound::tick);
		// Developer aid: runs config/nimbusclouds-profile.txt when it exists (see ProfileScript).
		ClientTickEvents.END_CLIENT_TICK.register(dev.nimbusclouds.client.debug.ProfileScript::tick);
		// Cloud shadows on Distant Horizons' terrain, which the game's depth never sees. The class is only
		// touched with DH installed: loading it checks DH's types.
		if (DistantHorizonsCompat.loaded()) {
			DistantHorizonsShadows.register();
		}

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
