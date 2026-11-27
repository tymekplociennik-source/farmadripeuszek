package pl.dripeuszek.farm;

// DRIPEUSZEKFARM-V2 (znacznik używany przez workflow do znalezienia projektu)

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CarrotsBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.HoeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

public class FarmBot {
    /** Przy zbieraniu/sadzeniu podchodzimy blisko (poziomo), żeby od razu podnosić dropy. */
    private static final double CLOSE = 1.3;
    /** Zasięg dla kopania, skrzyni i trybu bez chodzenia. */
    private static final double REACH = 3.8;
    private static final int SCAN_INTERVAL = 20;
    private static final int Y_RANGE = 4;
    private static final Random RNG = new Random();

    // tryby: 0 = zbieranie, 1 = sadzenie, 2 = kopanie (motyka)
    @SuppressWarnings("unchecked")
    private static final List<BlockPos>[] lists = new List[]{new ArrayList<BlockPos>(), new ArrayList<BlockPos>(), new ArrayList<BlockPos>()};
    private static final Set<BlockPos> blacklist = new HashSet<>();

    private static int scanTimer = 0;
    private static int cooldown = 0;
    private static boolean walking = false;

    private static BlockPos currentTarget = null;
    private static int currentMode = -1;
    private static float offX = 0, offZ = 0;
    private static int aimTicks = 0, walkTicks = 0;
    private static BlockPos lastActed = null;
    private static int acts = 0;

    private static int pickupTicks = 0;
    private static long pickupBlockedUntil = 0;

    private static float lastYawErr = 0;
    private static Hand plantHand = Hand.MAIN_HAND;
    private static Boolean savedAutoJump = null;

    // odkładanie do skrzyni
    private static long tickCount = 0;
    private static boolean depositing = false;
    private static long chestBlockedUntil = 0;
    private static int depWalkTicks = 0, depAim = 0, openTries = 0, chestFails = 0, lastTotal = -1, chestCd = 0;
    private static boolean selectingChest = false;

    // zaznaczanie stref
    private static Zone selecting = null;
    private static String selectingName = "";
    private static int selStep = 0;

    private static double nearScore;

    public static void reset(MinecraftClient mc) {
        for (List<BlockPos> l : lists) l.clear();
        blacklist.clear();
        scanTimer = 0;
        cooldown = 0;
        currentTarget = null;
        currentMode = -1;
        aimTicks = 0;
        walkTicks = 0;
        lastActed = null;
        acts = 0;
        pickupTicks = 0;
        pickupBlockedUntil = 0;
        depositing = false;
        chestBlockedUntil = 0;
        depWalkTicks = 0;
        depAim = 0;
        openTries = 0;
        chestFails = 0;
        lastTotal = -1;
        chestCd = 0;
        stopWalking(mc);
    }

    // ---------- zaznaczanie ----------

    public static void startSelect(MinecraftClient mc, Zone zone, String name) {
        selecting = zone;
        selectingChest = false;
        selectingName = name;
        selStep = 0;
        mc.setScreen(null);
        msg(mc, "Zaznaczanie (" + name + "): spójrz na blok i wciśnij ENTER – punkt A");
    }

    public static void startSelectChest(MinecraftClient mc) {
        selecting = null;
        selectingChest = true;
        mc.setScreen(null);
        msg(mc, "Zaznaczanie skrzyni: spójrz na skrzynię i wciśnij ENTER");
    }

    public static void cancelSelect() {
        selecting = null;
        selectingChest = false;
    }

    public static void confirm(MinecraftClient mc) {
        if ((selecting == null && !selectingChest) || mc.player == null) return;
        HitResult hr = mc.player.raycast(100.0, 0.0f, false);
        if (!(hr instanceof BlockHitResult bhr) || hr.getType() != HitResult.Type.BLOCK) {
            msg(mc, "\u00a7cNie patrzysz na żaden blok");
            return;
        }
        BlockPos pos = bhr.getBlockPos();
        if (selectingChest) {
            FarmConfig.chest = pos;
            selectingChest = false;
            FarmConfig.save();
            reset(mc);
            mc.setScreen(new FarmScreen());
            return;
        }
        if (selStep == 0) {
            selecting.a = pos;
            selecting.b = null;
            selStep = 1;
            msg(mc, "Punkt A ustawiony. Teraz spójrz na przeciwległy róg i wciśnij ENTER – punkt B");
        } else {
            selecting.b = pos;
            selecting = null;
            FarmConfig.save();
            reset(mc);
            mc.setScreen(new FarmScreen());
        }
    }

    private static void msg(MinecraftClient mc, String s) {
        if (mc.player != null) mc.player.sendMessage(Text.literal(s), true);
    }

    // ---------- główna pętla ----------

    public static void tick(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        tickCount++;
        if (!FarmConfig.enabled || p == null || mc.world == null || mc.interactionManager == null) {
            stopWalking(mc);
            restoreAutoJump(mc);
            return;
        }
        blockJumping(mc, p);
        if (mc.currentScreen != null) {
            if (depositing && mc.currentScreen instanceof GenericContainerScreen gcs) handleChest(mc, p, gcs);
            else stopWalking(mc);
            return;
        }
        ClientWorld w = mc.world;

        if (cooldown > 0) cooldown--;
        if (depositing || depositNeeded(p)) {
            if (deposit(mc, p, w)) return;
        }
        if (scanTimer-- <= 0) {
            scan(mc, w);
            scanTimer = SCAN_INTERVAL;
        }

        boolean haveCarrot = has(p, s -> s.isOf(Items.CARROT)) || p.getOffHandStack().isOf(Items.CARROT);
        boolean haveHoe = has(p, s -> s.getItem() instanceof HoeItem);

        // brak marchewek do sadzenia -> najpierw zbierz to, co leży na ziemi
        if (!haveCarrot && pickup(mc, p, w)) return;

        Vec3d pos = p.getPos();
        BlockPos best = null;
        int bestMode = -1;

        // zbieranie i sadzenie liczone razem: sadzenie ma pierwszeństwo, gdy jest tuż obok (świeżo zebrana grządka)
        BlockPos hv = nearest(0, w, pos, 1.0);
        double hs = nearScore;
        BlockPos pl = haveCarrot ? nearest(1, w, pos, 0.25) : null;
        double ps = nearScore;
        if (hv != null && (pl == null || hs <= ps)) {
            best = hv;
            bestMode = 0;
        } else if (pl != null) {
            best = pl;
            bestMode = 1;
        }
        if (best == null && haveHoe) {
            BlockPos t = nearest(2, w, pos, 1.0);
            if (t != null) {
                best = t;
                bestMode = 2;
            }
        }

        if (best == null) {
            currentTarget = null;
            if (pickup(mc, p, w)) return;
            stopWalking(mc);
            return;
        }

        if (!best.equals(currentTarget) || bestMode != currentMode) {
            currentTarget = best;
            currentMode = bestMode;
            offX = (RNG.nextFloat() - 0.5f) * 0.5f;
            offZ = (RNG.nextFloat() - 0.5f) * 0.5f;
            aimTicks = 0;
            walkTicks = 0;
        }

        Vec3d aim = aimPoint(bestMode, best);
        Vec3d eye = p.getEyePos();
        double horiz = Math.hypot(aim.x - p.getX(), aim.z - p.getZ());
        double range = bestMode == 2 ? REACH : (FarmConfig.walk ? CLOSE : REACH);

        if (horiz > range || eye.distanceTo(aim) > 4.4) {
            if (++walkTicks > 220) { // utknął – olewamy ten cel
                blacklist.add(best);
                currentTarget = null;
                stopWalking(mc);
                return;
            }
            walkTo(mc, p, aim);
            return;
        }

        stopWalking(mc);
        walkTicks = 0;

        // płynne celowanie; akcja dopiero, gdy kamera jest już prawie na celu
        float err = rotateToward(mc, p, aim);
        aimTicks++;
        if (err > 6f && aimTicks < 40) return;
        if (cooldown > 0) return;

        BlockHitResult hit = crosshairHit(mc, best, bestMode);
        if (hit == null) {
            if (aimTicks < 14) return; // jeszcze czekamy, aż celownik trafi w blok
            hit = new BlockHitResult(aim, Direction.UP, best, false);
        }

        // narzędzia: kilof anarchiczny / z Fortune w głównej ręce do zbierania, marchewki (offhand lub slot) do sadzenia, motyka do kopania
        if (bestMode == 0) {
            if (!ensurePickaxe(mc, p, w)) return;
        } else if (bestMode == 1) {
            if (!prepPlant(mc, p)) return;
        } else {
            if (!selectItem(mc, p, s -> s.getItem() instanceof HoeItem)) return;
        }

        if (best.equals(lastActed)) acts++;
        else {
            lastActed = best;
            acts = 1;
        }
        if (acts > 8) { // serwer nie przyjmuje akcji – olewamy
            blacklist.add(best);
            acts = 0;
            return;
        }

        switch (bestMode) {
            case 0 -> {
                mc.interactionManager.attackBlock(best, hit.getSide());
                p.swingHand(Hand.MAIN_HAND);
                // grządka pod zebraną marchewką od razu trafia na listę sadzenia
                BlockPos farmland = best.down();
                Zone pz = plantZone();
                if (!pz.isSet() || pz.contains(farmland)) lists[1].add(farmland);
            }
            case 1 -> {
                mc.interactionManager.interactBlock(p, plantHand, hit);
                p.swingHand(plantHand);
            }
            default -> {
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                p.swingHand(Hand.MAIN_HAND);
                Zone pz = plantZone();
                if (!pz.isSet() || pz.contains(best)) lists[1].add(best);
            }
        }
        cooldown = FarmConfig.delay + RNG.nextInt(3);
        if (RNG.nextInt(35) == 0) cooldown += 5 + RNG.nextInt(8); // czasem krótka "chwila zastanowienia"
    }

    private static Zone plantZone() {
        return FarmConfig.plant.isSet() ? FarmConfig.plant : FarmConfig.harvest;
    }

    private static BlockPos nearest(int m, ClientWorld w, Vec3d pos, double scale) {
        BlockPos best = null;
        double bs = Double.MAX_VALUE;
        lists[m].removeIf(bp -> !valid(m, bp, w));
        for (BlockPos bp : lists[m]) {
            if (blacklist.contains(bp)) continue;
            double dx = bp.getX() + 0.5 - pos.x, dz = bp.getZ() + 0.5 - pos.z;
            double h2 = dx * dx + dz * dz;
            if (!FarmConfig.walk && h2 > REACH * REACH) continue;
            double s = h2 * scale;
            if (s < bs) {
                bs = s;
                best = bp;
            }
        }
        nearScore = bs;
        return best;
    }

    /** Podnoszenie wyrzuconych marchewek. Zwraca true, gdy zajęło ten tick. */
    private static boolean pickup(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w) {
        if (tickCount < pickupBlockedUntil) return false;
        List<ItemEntity> items = w.getEntitiesByClass(ItemEntity.class,
                p.getBoundingBox().expand(12, 4, 12), e -> e.getStack().isOf(Items.CARROT));
        if (items.isEmpty()) {
            pickupTicks = 0;
            return false;
        }
        ItemEntity near = null;
        double bd = Double.MAX_VALUE;
        for (ItemEntity e : items) {
            double d = e.squaredDistanceTo(p);
            if (d < bd) {
                bd = d;
                near = e;
            }
        }
        if (++pickupTicks > 150) {
            pickupBlockedUntil = tickCount + 200;
            pickupTicks = 0;
            stopWalking(mc);
            return false;
        }
        double h = Math.hypot(near.getX() - p.getX(), near.getZ() - p.getZ());
        if (h > 0.8) walkTo(mc, p, near.getPos());
        else stopWalking(mc); // stoimy – dropy mają krótkie opóźnienie podniesienia
        return true;
    }

    // ---------- odkładanie do skrzyni ----------

    private static int countCarrots(ClientPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isOf(Items.CARROT)) n += s.getCount();
        }
        ItemStack off = p.getOffHandStack();
        if (off.isOf(Items.CARROT)) n += off.getCount();
        return n;
    }

    private static boolean hasMovable(ClientPlayerEntity p, int total) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isOf(Items.CARROT) && total - s.getCount() >= FarmConfig.keep) return true;
        }
        return false;
    }

    private static boolean depositNeeded(ClientPlayerEntity p) {
        if (FarmConfig.chest == null || tickCount < chestBlockedUntil) return false;
        int total = countCarrots(p);
        if (total - FarmConfig.keep >= 64) return true;
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getStack(i).isEmpty()) return false; // jest wolne miejsce
        }
        return hasMovable(p, total); // ekwipunek pełny
    }

    /** Idzie do skrzyni i ją otwiera. Zwraca true, gdy zajęło ten tick. */
    private static boolean deposit(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w) {
        BlockPos c = FarmConfig.chest;
        depositing = true;
        if (w.getBlockState(c).isAir()) {
            abortDeposit(mc, "\u00a7cW zaznaczonym miejscu nie ma skrzyni");
            return false;
        }
        Vec3d eye = p.getEyePos();
        Vec3d top = Vec3d.of(c).add(0.5, 0.95, 0.5);
        double horiz = Math.hypot(top.x - p.getX(), top.z - p.getZ());
        if (horiz > 2.5 || eye.distanceTo(top) > REACH) {
            if (++depWalkTicks > 400) {
                abortDeposit(mc, "\u00a7cNie mogę dojść do skrzyni");
                return false;
            }
            walkTo(mc, p, top);
            return true;
        }
        stopWalking(mc);
        depWalkTicks = 0;
        float err = rotateToward(mc, p, top);
        depAim++;
        if (err > 6f && depAim < 40) return true;
        if (cooldown > 0) return true;
        BlockHitResult hit = crosshairHit(mc, c, 0);
        if (hit == null) {
