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
    static final String NPC_TEXT = "Wyścigi łódek";   // napis nad NPC
    static final String PRIZE_TEXT = "skarpet";       // fragment nazwy nagrody
    static final int START_DELAY = 100;               // ticki po wejsciu na serwer (100 = 5 s)
    static final double MAX_DIST = 40;                // jak daleko "patrzy" po torze
    static final double LOOK_AHEAD = 30;              // dalej niz to nie liczy sie przy wyborze kierunku
    static final double SAFE_SIDE = 2.5;              // luz od bandy (ponizej tego lekko odpycha od sciany)
    static final double WALL_PUSH = 6;                // jak mocno odpychac od bandy (stopnie)
    static final double CENTER_GAIN = 4;              // jak mocno trzymac srodek toru (stopnie)
    static final double LOBBY_RADIUS = 25;            // blisko spawnu = koniec wyscigu
    static final boolean USE_ITEMS = true;            // uzywaj przedmiotow (Shift)
    static final boolean SHOW_SPEED = true;           // pokazuj predkosc nad paskiem (bloki/s)

    // sterowanie lodka (zwykle nie trzeba ruszac)
    static final double STEER_DEADZONE = 2.0;         // martwa strefa skretu (stopnie) - mniej = ostrzej, wiecej = plynniej
    static final double MAX_TURN_RATE = 6.0;          // max szybkosc obrotu lodki (stopnie na tick)
    static final double AIM_SMOOTH = 0.6;             // wygladzanie kierunku (0..1, mniej = plynniej)
    static final double TURN_LEAD = 1.0;              // jak mocno "wyprzedzac" zakret przy duzej predkosci
    // =======================================================

    enum State { JOIN, DRIVE, FINISH }

    // promienie wzgledem kursu lodki; indeksy: 0,1 = lewa banda, 11,12 = prawa banda, 6 = prosto
    private static final int[] ANGLES = {-90, -70, -50, -35, -20, -10, 0, 10, 20, 35, 50, 70, 90};
    private static final double[] SIDE_SAMPLES = {-0.55, 0.0, 0.55};   // lodka ma ~1.4 bloku szerokosci

    private KeyBinding toggleKey;
    private boolean enabled = true;
    private boolean initialized = false;
    private int worldTicks = 0;
    private State state = State.JOIN;
    private Vec3d lobbyPos = Vec3d.ZERO;

    // JOIN
    private int clickCd = 0, clicks = 0, noteCd = 0;
    // DRIVE
    private boolean leftLobby = false, hasMoved = false, iceMode = true, haveYaw = false, aimInit = false, haveMem = false;
    private int noBoat = 0, stuckTicks = 0, stuckCount = 0, reverseTicks = 0, reverseDir = 1, itemCd = 0, sneakTicks = 0, hudCd = 0;
    private Vec3d lastBoatPos = null;
    private double speed = 0;        // bloki na sekunde (wygladzone)
    private double lastYaw = 0, yawRate = 0;   // obrot lodki w stopniach na tick
    private double aimAbs = 0;       // wygladzony kierunek jazdy (absolutny yaw)
    private double memYaw = 0;       // zapamietany kierunek trasy (zeby nie jechac pod prad)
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
        leftLobby = false; hasMoved = false; haveYaw = false; aimInit = false; haveMem = false;
        noBoat = 0; stuckTicks = 0; stuckCount = 0; reverseTicks = 0;
        itemCd = 40; sneakTicks = 0; lastBoatPos = null; speed = 0; yawRate = 0; hudCd = 0;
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

        // ---------- predkosc, obrot i kurs lodki ----------
        Vec3d pos = boat.getPos();
        double dx = 0, dz = 0;
        if (lastBoatPos != null) { dx = pos.x - lastBoatPos.x; dz = pos.z - lastBoatPos.z; }
        lastBoatPos = pos;
        double hs = Math.hypot(dx, dz);                       // bloki na tick
        speed = speed * 0.6 + hs * 20 * 0.4;                  // bloki na sekunde
        if (speed > 1.5) hasMoved = true;

        double yaw = boat.getYaw();
        yawRate = haveYaw ? wrap(yaw - lastYaw) : 0;
        lastYaw = yaw;
        haveYaw = true;

        // na lodzie lodka slizga sie: kierunek ruchu (kurs) != kierunek dziobu.
        // Im szybciej jedziemy, tym bardziej patrzymy w strone kursu.
        double fx = -Math.sin(Math.toRadians(yaw)), fz = Math.cos(Math.toRadians(yaw));
        double wCourse = 0, ref = yaw;
        double courseYaw = yaw;
        if (hs > 0.08 && dx * fx + dz * fz > 0) {
            courseYaw = Math.toDegrees(Math.atan2(-dx, dz));
            double diff = wrap(courseYaw - yaw);
            if (Math.abs(diff) < 100) {
                wCourse = Math.min(1.0, (hs - 0.08) / 0.25);
                ref = yaw + wCourse * diff;
            }
        }
        // zapamietaj kierunek trasy (gdy jedziemy szybko), zeby po obrocie nie jechac pod prad
        if (speed > 8 && wCourse > 0.5) {
            if (!haveMem) { memYaw = courseYaw; haveMem = true; }
            else memYaw += wrap(courseYaw - memYaw) * 0.03;
        }

        // ---------- promienie po torze ----------
        iceMode = overIce(w, pos);
        double[] d = new double[ANGLES.length];
        for (int i = 0; i < ANGLES.length; i++) d[i] = castRay(w, pos, ref + ANGLES[i]);

        // kierunek: tam, gdzie najwiecej miejsca (stopnie wzgledem kursu)
        double sum = 0, wsum = 0;
        for (int i = 0; i < ANGLES.length; i++) {
            if (Math.abs(ANGLES[i]) >= 90) continue;
            double dc = Math.min(d[i], LOOK_AHEAD);
            double wt = dc * dc * dc;
            sum += ANGLES[i] * wt;
            wsum += wt;
        }
        double want = wsum > 1e-6 ? sum / wsum : 0;

        // trzymanie srodka toru + lekkie odpychanie od bandy
        double room = (d[11] + d[12]) - (d[0] + d[1]);        // > 0 = wiecej miejsca z prawej
        double denom = d[11] + d[12] + d[0] + d[1] + 1;
        double center = clamp(room / denom, -1, 1) * CENTER_GAIN;
        if (Math.min(d[11], d[12]) < SAFE_SIDE) center -= WALL_PUSH;
        if (Math.min(d[0], d[1]) < SAFE_SIDE) center += WALL_PUSH;
        want += center;

        // lodka obrocona pod prad -> zawracaj w strone zapamietanego kierunku trasy
        if (haveMem && Math.abs(wrap(memYaw - ref)) > 100) {
            double t = wrap(memYaw - ref);
            if (Math.abs(t) > 170) t = room >= 0 ? 85 : -85;
            want = clamp(t, -85, 85);
        }

        // wygladzanie (w ukladzie absolutnym, zeby obrot lodki nie psul filtra)
        double wantAbs = ref + want;
        if (!aimInit) { aimAbs = wantAbs; aimInit = true; }
        else aimAbs += wrap(wantAbs - aimAbs) * AIM_SMOOTH;

        // ---------- klawisze: zawsze do przodu, skret regulatorem ----------
        boolean fwd = true, back = false, right = false, left = false;

        if (reverseTicks > 0) {
            // krotkie wyjscie ze zablokowania: cofnij i obroc dziob w strone wolnego miejsca
            reverseTicks--;
            fwd = false;
            back = true;
            right = reverseDir > 0 && yawRate < 3.0;
            left = reverseDir < 0 && yawRate > -3.0;
            if (reverseTicks == 0) aimInit = false;
        } else {
            // wykrywanie zablokowania (dopiero gdy lodka juz kiedys ruszyla - nie w odliczaniu)
            if (hasMoved && speed < 0.5) stuckTicks++; else stuckTicks = 0;
            if (speed > 4) stuckCount = 0;
            if (stuckTicks > 30) {
                stuckTicks = 0;
                reverseTicks = 12 + 6 * Math.min(stuckCount, 3);
                stuckCount++;
                double rr = d[9] + d[10] + d[11] + d[12];
                double rl = d[0] + d[1] + d[2] + d[3];
                reverseDir = rr >= rl ? 1 : -1;
                if (stuckCount >= 3 && stuckCount % 2 == 1) reverseDir = -reverseDir;
            }

            // docelowy kierunek dziobu: przy duzej predkosci kreci "z wyprzedzeniem"
            double rel = wrap(aimAbs - ref);
            double headTarget = clamp(rel * (1.0 + TURN_LEAD * wCourse), -85, 85);
            double e = wrap(ref + headTarget - yaw);          // > 0 = trzeba skrecic w prawo
            // lodka na lodzie dlugo sie obraca - uwzgledniamy droge "hamowania" obrotu
            double pred = e - yawRate * Math.abs(yawRate) / 2.0;
            if (pred > STEER_DEADZONE && yawRate < MAX_TURN_RATE) right = true;
            else if (pred < -STEER_DEADZONE && yawRate > -MAX_TURN_RATE) left = true;
        }

        o.forwardKey.setPressed(fwd);
        o.backKey.setPressed(back);
        o.rightKey.setPressed(right);
        o.leftKey.setPressed(left);

        // uzywanie przedmiotow pod Shift
        if (USE_ITEMS) {
            if (sneakTicks > 0) { o.sneakKey.setPressed(true); sneakTicks--; }
            else if (--itemCd <= 0) {
                itemCd = 40;
                if (hasUsableItem(p)) sneakTicks = 3;
            }
        }

        if (SHOW_SPEED && --hudCd <= 0) {
            hudCd = 10;
            p.sendMessage(Text.literal("RaceBot: " + Math.round(speed) + " bl/s"), true);
        }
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

    // banda = dowolny blok z kolizja na wysokosci lodki (lodka ma tylko ~0.56 bloku wysokosci)
    private boolean wall(ClientWorld w, BlockPos pos) {
        return !w.getBlockState(pos).getCollisionShape(w, pos).isEmpty();
    }

    private boolean hasFloor(ClientWorld w, BlockPos bp) {
        BlockState s = w.getBlockState(bp);
        return !s.getCollisionShape(w, bp).isEmpty() || !s.getFluidState().isEmpty();
    }

    private boolean overIce(ClientWorld w, Vec3d pos) {
        BlockPos at = new BlockPos((int) Math.floor(pos.x), (int) Math.floor(pos.y + 0.15), (int) Math.floor(pos.z));
        return isIce(w.getBlockState(at.down())) || isIce(w.getBlockState(at.down(2)));
    }

    // punkt jest torem tylko gdy nie ma bandy, a pod spodem jest lod
    // (jesli lodka nie stoi na lodzie - dowolna podloga)
    private boolean onTrack(ClientWorld w, double x, double y, double z) {
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z), by = (int) Math.floor(y + 0.15);
        BlockPos at = new BlockPos(bx, by, bz);
        if (wall(w, at)) return false;
        if (iceMode) return isIce(w.getBlockState(at.down())) || isIce(w.getBlockState(at.down(2)));
        return hasFloor(w, at.down()) || hasFloor(w, at.down(2));
    }

    // promien o szerokosci lodki (3 punkty), zwraca odleglosc do konca toru / bandy
    private double castRay(ClientWorld w, Vec3d pos, double yawDeg) {
        double r = Math.toRadians(yawDeg);
        double fx = -Math.sin(r), fz = Math.cos(r);
        double px = -fz, pz = fx;
        for (double dist = 1; dist <= MAX_DIST; dist += 1.0) {
            for (double s : SIDE_SAMPLES) {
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

    private static double wrap(double a) {
        a %= 360.0;
        if (a >= 180.0) a -= 360.0;
        if (a < -180.0) a += 360.0;
        return a;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String norm(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase();
        return n.replace('ł', 'l');
    }
}
