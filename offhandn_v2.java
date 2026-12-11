package night.module.impl.combat;

import com.mojang.datafixers.util.Pair;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import night.events.EventTarget;
import night.events.impl.ItemUseEvent;
import night.events.impl.PacketReceiveEvent;
import night.events.impl.StrictTickEvent;
import night.events.impl.TickEvent;
import night.events.impl.UpdateWalkingPlayerEvent;
import night.module.Module;
import night.module.ModuleInfo;
import night.pingbypass.PingBypassState;
import night.setting.impl.BooleanSetting;
import night.setting.impl.ModeSetting;
import night.setting.impl.NumberSetting;
import night.setting.impl.RangeNumberSetting;
import night.util.inventory.InventoryUtil;

@ModuleInfo(name = "Offhand", description = "Always keeps a Totem of Undying in your offhand.", category = Module.Category.COMBAT)
public class Offhand extends Module {
   private enum SwapState {
      IDLE,
      PENDING_SWAP,
      SWAPPING,
      WAITING_CONFIRM,
      COOLDOWN
   }

   private static final int OFFHAND_SLOT = InventoryMenu.SHIELD_SLOT; // 45
   private static final int OFFHAND_SWAP_BUTTON = Inventory.SLOT_OFFHAND; // 40
   private static final int HOTBAR_MENU_OFFSET = InventoryMenu.USE_ROW_SLOT_START; // 36
   private static final int CONFIRM_TIMEOUT_TICKS = 2;
   private static final long DUPLICATE_POP_WINDOW_MS = 50L;

   public ModeSetting mode;
   public NumberSetting delay;
   public NumberSetting health;
   public BooleanSetting oneSeventeenPlus;
   public RangeNumberSetting strictDelay;

   private final AtomicReference<SwapState> state = new AtomicReference<>(SwapState.IDLE);
   private final AtomicBoolean pendingSwap = new AtomicBoolean(false);
   private final AtomicLong swapDelayTimer = new AtomicLong(0L);
   private final AtomicLong totemPopTimer = new AtomicLong(0L);
   private final AtomicInteger lastPopTick = new AtomicInteger(-1);
   private final AtomicInteger confirmWaitTicks = new AtomicInteger(0);
   private final AtomicLong lastSwapTick = new AtomicLong(-1L);
   private final AtomicInteger nextStrictDelayTicks = new AtomicInteger(0);
   private final AtomicLong lastKnownTotemMask = new AtomicLong(0L);

   public Offhand() {
      this.mode = new ModeSetting(
            "Mode",
            "Execution mode: Grim (MinecraftRunEvent + StrictTickEvent) or Vanilla (LocalPlayerPreTickEvent).",
            "Grim",
            new String[] { "Grim", "Vanilla" });
      this.delay = new NumberSetting("Delay", "Swap delay in milliseconds.", 50, 0, 500);
      this.health = new NumberSetting("Health", "Health threshold (including absorption) to keep a totem in offhand.",
            36.0F, 0.0F, 36.0F);
      this.oneSeventeenPlus = new BooleanSetting(
            "1.17+",
            "Uses SWAP container input (1.17+); when off, uses PICKUP clicks and client-side totem shrink on pop.",
            true);
      this.strictDelay = new RangeNumberSetting(
            "StrictDelay",
            "Random strict tick delay range (0-5 ticks, 0 = instant) for 1.17+ swaps.",
            0,
            5,
            0,
            5);
   }

   @Override
   public void onEnable() {
      this.resetState();
      if (mc.player != null && mc.player.inventoryMenu != null) {
         int size = Math.min(mc.player.inventoryMenu.slots.size(), 46);
         for (int i = 0; i < size; i++) {
            this.setLastKnownTotem(i, isTotem(mc.player.inventoryMenu.getSlot(i).getItem()));
         }
      }
   }

   @Override
   public void onDisable() {
      this.resetState();
   }

   private void resetState() {
      this.state.set(SwapState.IDLE);
      this.pendingSwap.set(false);
      this.swapDelayTimer.set(0L);
      this.totemPopTimer.set(0L);
      this.lastPopTick.set(-1);
      this.confirmWaitTicks.set(0);
      this.lastSwapTick.set(-1L);
      this.nextStrictDelayTicks.set(0);
      this.lastKnownTotemMask.set(0L);
   }

   private boolean shouldUseStrictTick() {
      return this.mode.getValue().equalsIgnoreCase("Grim");
   }

   private boolean isInstantStrict() {
      return this.oneSeventeenPlus.getValue()
            && this.strictDelay.getFirstValue() == 0
            && this.strictDelay.getSecondValue() == 0;
   }

   @EventTarget(priority = Integer.MAX_VALUE)
   public void onLocalPlayerPreTick(UpdateWalkingPlayerEvent event) {
      if (this.shouldUseStrictTick()) {
         return;
      }
      if (this.needsTotemInOffhand()) {
         this.swapToChosenItem();
      } else {
         this.markConfirmedIfTotemInOffhand();
      }
   }

   @EventTarget(priority = Integer.MAX_VALUE)
   public void onMinecraftRun(ItemUseEvent event) {
      if (!this.shouldUseStrictTick()) {
         return;
      }
      if (this.needsTotemInOffhand()) {
         if (this.isInstantStrict()) {
            this.performSwap();
            return;
         }
         this.pendingSwap.set(true);
         if (this.state.get() == SwapState.IDLE || this.state.get() == SwapState.COOLDOWN) {
            this.state.set(SwapState.PENDING_SWAP);
         }
      } else {
         this.markConfirmedIfTotemInOffhand();
      }
   }

   @EventTarget(priority = Integer.MAX_VALUE)
   public void onStrictTick(StrictTickEvent event) {
      if (!this.shouldUseStrictTick()) {
         return;
      }
      if (!this.pendingSwap.get()
            && this.state.get() != SwapState.PENDING_SWAP
            && !(this.state.get() != SwapState.WAITING_CONFIRM && this.needsTotemInOffhand())) {
         return;
      }
      this.performSwap();
   }

   @EventTarget(priority = Integer.MIN_VALUE)
   public void onClientTick(TickEvent event) {
      if (!this.isEnabled() || mc.player == null || mc.level == null) {
         return;
      }

      SwapState current = this.state.get();
      if (current == SwapState.WAITING_CONFIRM) {
         if (isTotem(mc.player.getOffhandItem())) {
            this.confirmWaitTicks.set(0);
            this.pendingSwap.set(false);
            this.state.set(SwapState.COOLDOWN);
            return;
         }
         if (this.confirmWaitTicks.incrementAndGet() >= CONFIRM_TIMEOUT_TICKS) {
            this.confirmWaitTicks.set(0);
            if (this.needsTotemInOffhand()) {
               this.pendingSwap.set(true);
               this.state.set(SwapState.PENDING_SWAP);
            } else {
               this.pendingSwap.set(false);
               this.state.set(SwapState.IDLE);
            }
         }
      } else if (current == SwapState.COOLDOWN) {
         long delayMs = Math.max(0L, this.delay.getValue().longValue());
         boolean msReady = System.currentTimeMillis() - this.swapDelayTimer.get() >= delayMs;
         long prevSwapTick = this.lastSwapTick.get();
         if (prevSwapTick > mc.player.tickCount) {
            this.lastSwapTick.set(-1L);
            this.nextStrictDelayTicks.set(0);
            prevSwapTick = -1L;
         }
         boolean strictReady = !this.oneSeventeenPlus.getValue()
               || prevSwapTick == -1L
               || mc.player.tickCount - prevSwapTick >= this.nextStrictDelayTicks.get();
         if (msReady && strictReady) {
            this.state.set(this.pendingSwap.get() ? SwapState.PENDING_SWAP : SwapState.IDLE);
         }
      }
   }

   @EventTarget(priority = Integer.MAX_VALUE)
   public void onPacketReceive(PacketReceiveEvent event) {
      if (!this.isEnabled() || PingBypassState.a()) {
         return;
      }

      if (event.getPacket() instanceof ClientboundEntityEventPacket packet && packet.getEventId() == 35) {
         this.runOnMainThread(() -> {
            if (!this.isEnabled() || PingBypassState.a() || mc.level == null || mc.player == null) {
               return;
            }
            if (packet.getEntity(mc.level) == mc.player) {
               this.onTotemPop();
            }
         });
         return;
      }

      if (event.getPacket() instanceof ClientboundContainerSetSlotPacket packet) {
         int containerId = packet.getContainerId();
         int slot = packet.getSlot();
         boolean slotHasTotem = isTotem(packet.getItem());
         this.runOnMainThread(() -> {
            if (!this.isEnabled() || mc.player == null) {
               return;
            }
            if (containerId == InventoryMenu.CONTAINER_ID) {
               this.setLastKnownTotem(slot, slotHasTotem);
               if (slot == OFFHAND_SLOT) {
                  this.handleOffhandSync(slotHasTotem);
               }
            }
         });
         return;
      }

      if (event.getPacket() instanceof ClientboundContainerSetContentPacket packet) {
         int containerId = packet.containerId();
         List<ItemStack> items = packet.items();
         this.runOnMainThread(() -> {
            if (!this.isEnabled() || mc.player == null || mc.player.containerMenu == null) {
               return;
            }
            if (containerId == InventoryMenu.CONTAINER_ID) {
               int size = Math.min(items.size(), 46);
               for (int i = 0; i < size; i++) {
                  this.setLastKnownTotem(i, isTotem(items.get(i)));
               }
               if (items.size() > OFFHAND_SLOT) {
                  this.handleOffhandSync(isTotem(items.get(OFFHAND_SLOT)));
               }
            } else if (containerId == mc.player.containerMenu.containerId) {
               this.handleOffhandSync(isTotem(mc.player.getOffhandItem()));
            }
         });
         return;
      }

      if (event.getPacket() instanceof ClientboundSetEquipmentPacket packet) {
         int entityId = packet.getEntity();
         List<Pair<EquipmentSlot, ItemStack>> slots = packet.getSlots();
         this.runOnMainThread(() -> {
            if (!this.isEnabled() || mc.player == null || entityId != mc.player.getId()) {
               return;
            }
            for (Pair<EquipmentSlot, ItemStack> entry : slots) {
               if (entry.getFirst() == EquipmentSlot.OFFHAND) {
                  boolean hasTotem = isTotem(entry.getSecond());
                  this.setLastKnownTotem(OFFHAND_SLOT, hasTotem);
                  this.handleOffhandSync(hasTotem);
                  break;
               }
            }
         });
      }
   }

   private void runOnMainThread(Runnable task) {
      if (mc.isSameThread()) {
         task.run();
      } else {
         mc.execute(task);
      }
   }

   private void handleOffhandSync(boolean offhandHasTotem) {
      if (offhandHasTotem) {
         this.confirmWaitTicks.set(0);
         this.pendingSwap.set(false);
         if (this.state.get() == SwapState.WAITING_CONFIRM || this.state.get() == SwapState.PENDING_SWAP) {
            this.state.set(SwapState.COOLDOWN);
         }
         return;
      }

      if (this.needsTotemInOffhand()) {
         this.pendingSwap.set(true);
         if (!this.shouldUseStrictTick() || this.isInstantStrict()) {
            this.performSwap();
         } else {
            this.state.set(SwapState.PENDING_SWAP);
         }
      }
   }

   private void onTotemPop() {
      if (!this.isEnabled() || mc.player == null || mc.level == null) {
         return;
      }

      long now = System.currentTimeMillis();
      int currentTick = mc.player.tickCount;
      if (this.lastPopTick.get() == currentTick && now - this.totemPopTimer.get() < DUPLICATE_POP_WINDOW_MS) {
         return;
      }
      this.lastPopTick.set(currentTick);
      this.totemPopTimer.set(now);

      ItemStack offhandStack = mc.player.getOffhandItem();
      ItemStack mainhandStack = mc.player.getMainHandItem();
      int mainhandSlot = HOTBAR_MENU_OFFSET + mc.player.getInventory().getSelectedSlot();

      int poppedSlot = -1;
      ItemStack poppedStack = ItemStack.EMPTY;

      if (isTotem(offhandStack)) {
         poppedSlot = OFFHAND_SLOT;
         poppedStack = offhandStack;
      } else if (isTotem(mainhandStack)) {
         poppedSlot = mainhandSlot;
         poppedStack = mainhandStack;
      } else if (this.isLastKnownTotem(OFFHAND_SLOT)) {
         poppedSlot = OFFHAND_SLOT;
         poppedStack = offhandStack;
      } else if (this.isLastKnownTotem(mainhandSlot)) {
         poppedSlot = mainhandSlot;
         poppedStack = mainhandStack;
      }

      if (poppedSlot != -1) {
         if (!poppedStack.isEmpty() && isTotem(poppedStack)) {
            poppedStack.shrink(1);
         }
         this.setLastKnownTotem(poppedSlot, isTotem(poppedStack));
      }

      if (this.shouldUseStrictTick() && !this.isInstantStrict()) {
         this.pendingSwap.set(true);
         this.state.set(SwapState.PENDING_SWAP);
      } else {
         this.performSwap();
      }
   }

   private boolean isSwapEnvironmentReady() {
      if (!this.isEnabled() || mc.player == null || mc.level == null || mc.gameMode == null || !mc.isSameThread()) {
         return false;
      }
      if (PingBypassState.a() || !mc.player.isAlive() || mc.player.isDeadOrDying()) {
         return false;
      }
      return mc.player.containerMenu != null;
   }

   private boolean isHealthBelowThreshold() {
      if (mc.player == null) {
         return false;
      }
      float totalHealth = mc.player.getHealth() + mc.player.getAbsorptionAmount();
      return totalHealth <= this.health.getValue().floatValue();
   }

   private boolean needsTotemInOffhand() {
      if (!this.isSwapEnvironmentReady()) {
         return false;
      }
      if (!this.isHealthBelowThreshold()) {
         return false;
      }
      if (isTotem(mc.player.getOffhandItem())) {
         return false;
      }
      return this.findTotemInvSlot() != -1;
   }

   private void markConfirmedIfTotemInOffhand() {
      if (mc.player != null && isTotem(mc.player.getOffhandItem())) {
         this.pendingSwap.set(false);
         this.confirmWaitTicks.set(0);
         if (this.state.get() == SwapState.WAITING_CONFIRM || this.state.get() == SwapState.PENDING_SWAP) {
            this.state.set(SwapState.COOLDOWN);
         }
      }
   }

   private void swapToChosenItem() {
      if (this.shouldUseStrictTick()) {
         this.pendingSwap.set(true);
         if (this.state.get() == SwapState.IDLE || this.state.get() == SwapState.COOLDOWN) {
            this.state.set(SwapState.PENDING_SWAP);
         }
         return;
      }
      this.performSwap();
   }

   private void performSwap() {
      if (!this.isSwapEnvironmentReady()) {
         return;
      }

      if (isTotem(mc.player.getOffhandItem())) {
         this.pendingSwap.set(false);
         this.confirmWaitTicks.set(0);
         this.state.set(SwapState.IDLE);
         return;
      }

      if (!this.isHealthBelowThreshold()) {
         this.pendingSwap.set(false);
         this.state.set(SwapState.IDLE);
         return;
      }

      long currentTick = mc.player.tickCount;
      long prevSwapTick = this.lastSwapTick.get();
      if (prevSwapTick > currentTick) {
         this.lastSwapTick.set(-1L);
         this.nextStrictDelayTicks.set(0);
         prevSwapTick = -1L;
      }
      if (prevSwapTick != -1L) {
         if (this.oneSeventeenPlus.getValue()) {
            if (currentTick - prevSwapTick < this.nextStrictDelayTicks.get()) {
               return;
            }
         } else if (currentTick == prevSwapTick) {
            return;
         }
      }

      long now = System.currentTimeMillis();
      long delayMs = Math.max(0L, this.delay.getValue().longValue());
      if (!this.isInstantStrict() && now - this.swapDelayTimer.get() < delayMs) {
         return;
      }

      int chosenInvSlot = this.findTotemInvSlot();
      if (chosenInvSlot == -1) {
         this.pendingSwap.set(false);
         this.state.set(SwapState.IDLE);
         return;
      }

      AbstractContainerMenu menu = mc.player.containerMenu;
      int containerId = menu.containerId;
      int chosenContainerSlot = InventoryUtil.e(chosenInvSlot);
      if (chosenContainerSlot < 0 || chosenContainerSlot >= menu.slots.size()) {
         return;
      }

      this.state.set(SwapState.SWAPPING);

      boolean inPlayerMenu = menu == mc.player.inventoryMenu;
      boolean useSilentInventoryPackets = this.shouldUseStrictTick()
            && inPlayerMenu
            && !(mc.gui.screen() instanceof InventoryScreen)
            && !(mc.gui.screen() instanceof CreativeModeInventoryScreen);

      boolean stoppedSprint = false;
      if (useSilentInventoryPackets) {
         stoppedSprint = InventoryUtil.beginInventorySwap();
      }

      try {
         if (this.oneSeventeenPlus.getValue() || !inPlayerMenu) {
            mc.gameMode.handleContainerInput(
                  containerId,
                  chosenContainerSlot,
                  OFFHAND_SWAP_BUTTON,
                  ContainerInput.SWAP,
                  mc.player);
         } else {
            this.swapSlotsWithPickup(chosenContainerSlot);
         }
      } finally {
         if (useSilentInventoryPackets) {
            this.sendSilentClose(containerId);
            InventoryUtil.endInventorySwap(stoppedSprint);
         }
      }

      this.pendingSwap.set(false);
      this.lastSwapTick.set(currentTick);
      this.swapDelayTimer.set(System.currentTimeMillis());
      if (this.oneSeventeenPlus.getValue()) {
         int min = this.strictDelay.getFirstValue();
         int max = Math.max(min, this.strictDelay.getSecondValue());
         this.nextStrictDelayTicks.set(min == max ? min : ThreadLocalRandom.current().nextInt(min, max + 1));
      } else {
         this.nextStrictDelayTicks.set(0);
      }
      this.confirmWaitTicks.set(0);
      this.state.set(isTotem(mc.player.getOffhandItem()) ? SwapState.COOLDOWN : SwapState.WAITING_CONFIRM);
   }

   private void swapSlotsWithPickup(int chosenContainerSlot) {
      int containerId = mc.player.inventoryMenu.containerId;
      mc.gameMode.handleContainerInput(containerId, chosenContainerSlot, 0, ContainerInput.PICKUP, mc.player);
      mc.gameMode.handleContainerInput(containerId, OFFHAND_SLOT, 0, ContainerInput.PICKUP, mc.player);
      if (!mc.player.inventoryMenu.getCarried().isEmpty()) {
         mc.gameMode.handleContainerInput(containerId, chosenContainerSlot, 0, ContainerInput.PICKUP, mc.player);
      }
   }

   private void sendSilentClose(int containerId) {
      if (mc.player == null || mc.getConnection() == null) {
         return;
      }
      mc.getConnection().send(new ServerboundContainerClosePacket(containerId));
   }

   private int findTotemInvSlot() {
      if (mc.player == null) {
         return -1;
      }
      Inventory inventory = mc.player.getInventory();
      for (int i = 0; i <= 8; i++) {
         if (isTotem(inventory.getItem(i))) {
            return i;
         }
      }
      for (int i = 9; i <= 35; i++) {
         if (isTotem(inventory.getItem(i))) {
            return i;
         }
      }
      return -1;
   }

   private void setLastKnownTotem(int slot, boolean hasTotem) {
      if (slot < 0 || slot >= 46) {
         return;
      }
      long bit = 1L << slot;
      this.lastKnownTotemMask.getAndUpdate(mask -> hasTotem ? (mask | bit) : (mask & ~bit));
   }

   private boolean isLastKnownTotem(int slot) {
      if (slot < 0 || slot >= 46) {
         return false;
      }
      return (this.lastKnownTotemMask.get() & (1L << slot)) != 0L;
   }

   private static boolean isTotem(ItemStack stack) {
      return stack != null && !stack.isEmpty() && stack.is(Items.TOTEM_OF_UNDYING);
   }

   @Override
   public String getDisplayInfo() {
      if (mc.player == null || mc.level == null) {
         return "0";
      }
      return String.valueOf(mc.player.getInventory().countItem(Items.TOTEM_OF_UNDYING));
   }
}
