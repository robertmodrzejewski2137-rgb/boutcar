package pl.racebot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.EnderChestBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.text.Normalizer;

public class RaceBotClient implements ClientModInitializer {

    // ===================== USTAWIENIA =====================
    static final String NPC_TEXT = "wyścigi łódek";   // napis nad NPC
    static final String PRIZE_TEXT = "skarpet";       // fragment nazwy nagrody
    static final int START_DELAY = 100;               // ticki po wejsciu na serwer (100 = 5 s)
    static final double MAX_DIST = 40;                // jak daleko "patrzy" po torze
    static final double SAFE_SIDE = 2.5;              // luz od bandy
    static final double LOBBY_RADIUS = 25;            // blisko spawnu = koniec wyscigu
    static final boolean USE_ITEMS = true;            // uzywaj przedmiotow (Shift)
    // =======================================================

    enum State { JOIN, DRIVE, FINISH }

    private static final int[] ANGLES = {-90, -70, -50, -30, -15, 0, 15, 30, 50, 70, 90};

    private KeyBinding toggleKey;
    private boolean enabled = true;
    private boolean initialized = false;
    private int worldTicks = 0;
    private State state = State.JOIN;
    private Vec3d lobbyPos = Vec3d.ZERO;

    // JOIN
    private int clickCd = 0, clicks = 0, noteCd = 0;
    // DRIVE
    private boolean leftLobby = false;
    private int noBoat = 0, stuckTicks = 0, reverseTicks = 0, itemCd = 0, sneakTicks = 0;
    private Vec3d lastBoatPos = null;
    private double speed = 0;
    // FINISH
    private int finishTicks = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.racebot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "category.racebot"));
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
    }

    // ===================== GLOWNA PETLA =====================
    private void tick(MinecraftClient mc) {
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) releaseKeys(mc);
            else initialized = false;
            if (mc.player != null) mc.player.sendMessage(Text.literal("RaceBot: " + (enabled ? "WŁĄCZONY" : "wyłączony")), true);
        }
        ClientPlayerEntity p = mc.player;
        ClientWorld w = mc.world;
        if (p == null || w == null) { initialized = false; worldTicks = 0; return; }
        if (!enabled) return;

        if (clickCd > 0) clickCd--;
        if (noteCd > 0) noteCd--;

        if (!initialized) {
            if (++worldTicks < START_DELAY) return;
            initialized = true;
            lobbyPos = p.getPos();
            state = p.hasVehicle() ? State.DRIVE : State.JOIN;
            resetDrive();
            note(p, "RaceBot startuje (K = wyłącz)");
        }
        if (mc.currentScreen != null && state != State.FINISH) return;

        releaseKeys(mc);
        switch (state) {
            case JOIN -> join(mc, p, w);
            case DRIVE -> drive(mc, p, w);
            case FINISH -> finish(mc, p, w);
        }
    }

    // ===================== JOIN: klik w NPC =====================
    private void join(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w) {
        if (p.hasVehicle()) { state = State.DRIVE; resetDrive(); return; }

        Entity label = findLabel(w, p);
        if (label == null) { note(p, "Nie widzę NPC \"" + NPC_TEXT + "\""); return; }
        Entity target = findNpcNear(w, p, label);

        Vec3d tp = target.getPos();
        if (p.getPos().distanceTo(tp) > 2.6) {
            walkTo(mc, p, tp);
            return;
        }
        lookAt(p, tp.add(0, target.getHeight() / 2.0, 0));
        if (clickCd <= 0) {
            if (clicks % 2 == 0) mc.interactionManager.interactEntity(p, target, Hand.MAIN_HAND);
            else mc.interactionManager.attackEntity(p, target);
            p.swingHand(Hand.MAIN_HAND);
            clicks++;
            clickCd = 40;
        }
    }

    private Entity findLabel(ClientWorld w, ClientPlayerEntity p) {
        String needle = norm(NPC_TEXT);
        Entity best = null;
        double bd = Double.MAX_VALUE;
        for (Entity e : w.getEntities()) {
            if (e == p) continue;
            String s = norm(e.getDisplayName().getString());
            if (!s.contains(needle)) continue;
            double d = e.squaredDistanceTo(p);
            if (d < bd) { bd = d; best = e; }
        }
        return best;
    }

    // napis to zwykle armor stand nad NPC - szukamy prawdziwego NPC obok
    private Entity findNpcNear(ClientWorld w, ClientPlayerEntity p, Entity label) {
        if (!(label instanceof ArmorStandEntity)) return label;
        Entity best = label;
        double bd = 16.0;
        for (Entity e : w.getEntities()) {
            if (e == p || e == label || e instanceof ArmorStandEntity || !(e instanceof LivingEntity)) continue;
            double d = e.squaredDistanceTo(label);
            if (d < bd) { bd = d; best = e; }
        }
        return best;
    }

    // ===================== DRIVE: jazda po lodzie =====================
    private void resetDrive() {
        leftLobby = false; noBoat = 0; stuckTicks = 0; reverseTicks = 0;
        itemCd = 40; sneakTicks = 0; lastBoatPos = null; speed = 0;
    }

    private void drive(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w) {
        GameOptions o = mc.options;

        // koniec wyscigu = teleport pod lobby
        double dl = p.getPos().distanceTo(lobbyPos);
        if (dl > LOBBY_RADIUS + 10) leftLobby = true;
        if (leftLobby && dl < LOBBY_RADIUS) { startFinish(); return; }

        Entity boat = p.getVehicle();
        if (boat == null) {
            // wypadl z lodki / wyscig sie skonczyl
            if (++noBoat > 200) startFinish();
            return;
        }
        noBoat = 0;

        Vec3d pos = boat.getPos();
        if (lastBoatPos != null) speed = speed * 0.7 + pos.distanceTo(lastBoatPos) * 20 * 0.3;
        lastBoatPos = pos;
        float yaw = boat.getYaw();

        // uzywanie przedmiotow pod Shift
        if (USE_ITEMS) {
            if (sneakTicks > 0) { o.sneakKey.setPressed(true); sneakTicks--; }
            else if (--itemCd <= 0) {
                itemCd = 40;
                if (hasUsableItem(p)) sneakTicks = 3;
            }
        }

        // promienie: dodatni kat = w prawo (yaw rosnie zgodnie z ruchem wskazowek)
        double[] d = new double[ANGLES.length];
        for (int i = 0; i < ANGLES.length; i++) d[i] = castRay(w, pos, yaw + ANGLES[i]);
        double d90 = d[10], d70 = d[9], dm90 = d[0], dm70 = d[1];

        // kierunek: tam, gdzie najwiecej miejsca
        double sum = 0, wsum = 0;
        for (int i = 0; i < ANGLES.length; i++) {
            if (Math.abs(ANGLES[i]) >= 90) continue;
            double wt = d[i] * d[i] * d[i];
            sum += Math.toRadians(ANGLES[i]) * wt;
            wsum += wt;
        }
        double target = wsum > 0 ? sum / wsum : 0;

        // trzymanie srodka toru
        double centering = ((d90 + d70) - (dm90 + dm70)) / (2 * MAX_DIST) * 0.9;
        if (Math.min(d90, d70) < SAFE_SIDE) centering -= 0.5;     // banda z prawej -> w lewo
        if (Math.min(dm90, dm70) < SAFE_SIDE) centering += 0.5;   // banda z lewej -> w prawo

        double steer = target + centering;

        // gaz / hamowanie
        double front = Math.min(d[5], Math.min(d[4], d[6]));
        double brakeDist = 3 + speed * 0.35;
        int forward = 1;
        if (front < brakeDist && Math.abs(steer) > 0.35) forward = -1;
        else if (front < brakeDist * 0.6) forward = 0;

        // zablokowanie -> cofanie
        if (speed < 0.3 && reverseTicks == 0) stuckTicks++; else if (speed >= 0.3) stuckTicks = 0;
        if (stuckTicks > 30) { reverseTicks = 25; stuckTicks = 0; }
        if (reverseTicks > 0) { reverseTicks--; forward = -1; steer = -steer; }

        o.rightKey.setPressed(steer > 0.06);
        o.leftKey.setPressed(steer < -0.06);
        o.forwardKey.setPressed(forward > 0);
        o.backKey.setPressed(forward < 0);
    }

    private boolean hasUsableItem(ClientPlayerEntity p) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (!s.isEmpty() && !norm(s.getName().getString()).contains(norm(PRIZE_TEXT))) return true;
        }
        return false;
    }

    // ===================== TOR: LOD =====================
    private static boolean isIce(BlockState s) {
        Block b = s.getBlock();
        return b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.BLUE_ICE || b == Blocks.FROSTED_ICE;
    }

    private boolean wall(ClientWorld w, BlockPos pos) {
        BlockState s = w.getBlockState(pos);
        return !isIce(s) && !s.getCollisionShape(w, pos).isEmpty();
    }

    // punkt jest torem tylko gdy pod lodka jest lod i nie ma przeszkody
    private boolean onTrack(ClientWorld w, double x, double y, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z), by = (int) Math.floor(y + 0.05);
        BlockPos at = new BlockPos(bx, by, bz);
        if (wall(w, at) || wall(w, at.up())) return false;
        return isIce(w.getBlockState(at.down())) || isIce(w.getBlockState(at.down(2)));
    }

    // promien o szerokosci lodki (3 punkty), zwraca odleglosc do konca toru / bandy
    private double castRay(ClientWorld w, Vec3d pos, double yawDeg) {
        double r = Math.toRadians(yawDeg);
        double fx = -Math.sin(r), fz = Math.cos(r);
        double px = -fz, pz = fx;
        for (double dist = 1; dist <= MAX_DIST; dist += 1.0) {
            for (double s : new double[]{-1.0, 0, 1.0}) {
                if (!onTrack(w, pos.x + fx * dist + px * s, pos.y, pos.z + fz * dist + pz * s)) return dist - 1;
            }
        }
        return MAX_DIST;
    }

    // ===================== FINISH: skarpety do enderchesta =====================
    private void startFinish() { state = State.FINISH; finishTicks = 0; clickCd = 0; }

    private void finish(MinecraftClient mc, ClientPlayerEntity p, ClientWorld w) {
        finishTicks++;
        if (finishTicks < 60) return;                       // czas na odebranie nagrody
        if (finishTicks > 1200) { state = State.JOIN; return; }
        if (p.hasVehicle() && !(p.currentScreenHandler instanceof GenericContainerScreenHandler)) {
            state = State.DRIVE; resetDrive(); return;
        }

        if (p.currentScreenHandler instanceof GenericContainerScreenHandler gh && mc.currentScreen != null) {
            for (int i = gh.getRows() * 9; i < gh.slots.size(); i++) {
                ItemStack s = gh.getSlot(i).getStack();
                if (!s.isEmpty() && norm(s.getName().getString()).contains(norm(PRIZE_TEXT))) {
                    mc.interactionManager.clickSlot(gh.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                    return;
                }
            }
            p.closeHandledScreen();
            state = State.JOIN; clicks = 0; clickCd = 40;
            return;
        }

        BlockPos chest = findChest(w, p, 16);
        if (chest == null) { note(p, "Nie widzę enderchesta"); if (finishTicks > 300) state = State.JOIN; return; }
        Vec3d c = Vec3d.ofCenter(chest);
        if (p.getEyePos().distanceTo(c) > 3.5) { walkTo(mc, p, c); return; }
        lookAt(p, c);
        if (clickCd <= 0) {
            mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(c, Direction.UP, chest, false));
            clickCd = 25;
        }
    }

    private BlockPos findChest(ClientWorld w, ClientPlayerEntity p, int r) {
        BlockPos o = p.getBlockPos(), best = null;
        double bd = Double.MAX_VALUE;
        for (int x = -r; x <= r; x++)
            for (int y = -4; y <= 4; y++)
                for (int z = -r; z <= r; z++) {
                    BlockPos bp = o.add(x, y, z);
                    if (w.getBlockState(bp).getBlock() instanceof EnderChestBlock) {
                        double d = bp.getSquaredDistance(o);
                        if (d < bd) { bd = d; best = bp; }
                    }
                }
        return best;
    }

    // ===================== NARZEDZIA =====================
    private void walkTo(MinecraftClient mc, ClientPlayerEntity p, Vec3d t) {
        double dx = t.x - p.getX(), dz = t.z - p.getZ();
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90));
        p.setPitch(0);
        mc.options.forwardKey.setPressed(true);
        mc.options.sprintKey.setPressed(true);
        if (p.horizontalCollision && p.isOnGround()) mc.options.jumpKey.setPressed(true);
    }

    private void lookAt(ClientPlayerEntity p, Vec3d t) {
        Vec3d e = p.getEyePos();
        double dx = t.x - e.x, dy = t.y - e.y, dz = t.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90));
        p.setPitch((float) -Math.toDegrees(Math.atan2(dy, h)));
    }

    private void releaseKeys(MinecraftClient mc) {
        GameOptions o = mc.options;
        o.forwardKey.setPressed(false);
        o.backKey.setPressed(false);
        o.leftKey.setPressed(false);
        o.rightKey.setPressed(false);
        o.jumpKey.setPressed(false);
        o.sprintKey.setPressed(false);
        o.sneakKey.setPressed(false);
    }

    private void note(ClientPlayerEntity p, String msg) {
        if (noteCd > 0) return;
        noteCd = 100;
        p.sendMessage(Text.literal("RaceBot: " + msg), true);
    }

    private static String norm(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase();
        return n.replace('ł', 'l');
    }
}
