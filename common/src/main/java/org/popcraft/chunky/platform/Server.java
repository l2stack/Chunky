package org.popcraft.chunky.platform;

import org.popcraft.chunky.integration.Integration;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface Server {
    Map<String, Integration> getIntegrations();

    Optional<World> getWorld(String name);

    List<World> getWorlds();

    int getMaxWorldSize();

    Sender getConsole();

    Collection<Player> getPlayers();

    Optional<Player> getPlayer(String name);

    Config getConfig();

    default boolean isTurboSupported() {
        return false;
    }

    default TurboPlatform getTurboPlatform() {
        return TurboPlatform.NONE;
    }
}
