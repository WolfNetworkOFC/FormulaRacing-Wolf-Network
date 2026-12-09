package dev.EfraGroup.formulaRacing.Event;

import dev.EfraGroup.formulaRacing.Heat.Heats;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import java.util.UUID;

/**
 * Fired when a driver swap occurs in a boat-switching heat.
 * Mirrors TimingSystem's api.events.driver.DriverSwapEvent.
 */
public class DriverSwapEvent extends Event {

    public enum SwapType {
        RIGHT_CLICK,
        OFFLINE_REPLACEMENT
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID oldDriverUUID;
    private final UUID newDriverUUID;
    private final int heatId;
    private final SwapType swapType;

    public DriverSwapEvent(UUID oldDriverUUID, UUID newDriverUUID, Heats heat, SwapType swapType) {
        this.oldDriverUUID = oldDriverUUID;
        this.newDriverUUID = newDriverUUID;
        this.heatId = (heat != null ? heat.getId() : -1);
        this.swapType = swapType;
    }

    public UUID getOldDriverUUID() {
        return oldDriverUUID;
    }

    public UUID getNewDriverUUID() {
        return newDriverUUID;
    }

    public int getHeatId() {
        return heatId;
    }

    public SwapType getSwapType() {
        return swapType;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
