package org.rlplayer.android;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

final class DspHintGpuStartupContract {
    static final long MS = 1_000_000L, BLOCK = 11_609_977L, WORK = 11_580_000L;
    static final class Platform implements DspHintSession.Platform, DspHintSession.Session {
        long now, water, target;
        int thermal, opens, closes;
        boolean qualifying;
        final List<Boolean> efficiency = new ArrayList<>();
        final List<Long> duration = new ArrayList<>();
        @Override public DspHintSession.Session open(int[] tids, long requested) {
            require(java.util.Arrays.equals(tids, new int[]{123,124}), "actual two workers passed through");
            ++opens; target = requested; return this;
        }
        @Override public int thermalStatus() { return thermal; }
        @Override public float thermalHeadroom() { return .23f; }
        @Override public void updateTarget(long requested) { target = requested; }
        @Override public void report(long actual) { duration.add(actual); }
        @Override public boolean preferEfficiency(boolean enabled) { efficiency.add(enabled); return true; }
        @Override public void close() { ++closes; }

        void tick(DspHintSession session, long waterMs) {
            now += 250 * MS;
            water = waterMs;
            require(session.onCpuWork(123,124,BLOCK,WORK) == 1, "actual report accepted");
            DspHintSession.Facts facts = session.facts();
            require(facts.bufferMs() == waterMs && facts.actualNs() == WORK && facts.blockNs() == BLOCK,
                    "never replace actual buffer, work or block duration");
            System.out.printf("qualifying=%s, water=%d, load=%s, targetNs=%d, efficiency=%s%n",
                    qualifying, waterMs, facts.load(), facts.targetNs(), facts.efficiencyRequested());
        }
    }

    static DspHintSession policy(Platform fake, boolean baseline) throws ReflectiveOperationException {
        if (baseline) return new DspHintSession(fake, "", () -> fake.now, () -> fake.water);
        return DspHintSession.class.getDeclaredConstructor(DspHintSession.Platform.class, String.class,
                LongSupplier.class, LongSupplier.class, BooleanSupplier.class).newInstance(
                fake, "", (LongSupplier) () -> fake.now, (LongSupplier) () -> fake.water,
                (BooleanSupplier) () -> fake.qualifying);
    }

    static boolean phase(DspHintSession session) throws ReflectiveOperationException {
        return (boolean) session.facts().getClass().getDeclaredMethod("gpuStartupTrial").invoke(session.facts());
    }

    public static void main(String[] args) throws Exception {
        boolean baseline = args.length > 0 && "37".equals(args[0]);
        Platform fake = new Platform();
        DspHintSession session = policy(fake, baseline);
        fake.qualifying = true;
        require(session.facts().reports() == 0, "no false performance samples");
        fake.tick(session,0);
        fake.tick(session,570);
        for (long water : new long[]{1300,1497,3200,6100,7500}) {
            fake.tick(session, water);
            require(!session.facts().efficiencyRequested() && fake.target <= .75 * BLOCK,
                    "GPU pre-start wants safe CPU headroom at " + water + " ms water; no efficiency");
            if (!baseline) require(phase(session), "phase marked through every qualifying publication");
        }
        fake.qualifying = false;
        fake.tick(session,7500);
        require(!phase(session) && session.facts().efficiencyRequested() && fake.target > BLOCK,
                "same real high water returns to normal reserve immediately after admission/lifecycle exit");
        fake.tick(session,80);
        require(!session.facts().efficiencyRequested() && fake.target < BLOCK, "ordinary low-water guard retained");
        require(fake.duration.stream().allMatch(ns -> ns == WORK), "actual work remains unmodified");

        fake.qualifying = true;
        fake.tick(session,3200);
        session.setPlaying(false);
        session.checkControl();
        require(!phase(session) && !session.facts().active() && fake.closes == 1, "pause clears phase and closes session");
        fake.qualifying = false;
        session.setPlaying(true);
        fake.tick(session,7500);
        require(fake.opens == 2 && !phase(session) && session.facts().efficiencyRequested(),
                "resume after interrupted plan starts normal scheduling");
        session.seek();
        session.checkControl();
        require(!phase(session) && !session.facts().active() && fake.closes == 2,
                "seek tears down the active policy");
        fake.tick(session,7500);
        session.endPass("render_finished");
        require(!phase(session) && session.facts().closed() && fake.opens == fake.closes, "clean route completion");

        Platform thermal = new Platform();
        thermal.thermal = 3;
        thermal.qualifying = true;
        DspHintSession hot = policy(thermal, false);
        thermal.tick(hot,4200);
        require(phase(hot) && hot.facts().load().equals("thermal_pressure") && thermal.target > .75 * BLOCK
                && thermal.target <= .84 * BLOCK && !hot.facts().efficiencyRequested(), "thermal guard still softens the target");
        hot.endPass("render_finished");
        System.out.println("PASS Adreno qualifying, steady, pause, seek, closing and hot low-water targets");
    }

    static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}

