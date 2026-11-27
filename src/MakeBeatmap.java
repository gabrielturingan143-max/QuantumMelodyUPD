import javax.sound.sampled.*;
import java.io.File;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Builds beatmap.csv for RhythmGame.java from your two tracks.
 *
 * What goes into the chart
 *   VOICE ARROWS (from voice.wav)
 *     - an arrow wherever the sung pitch changes AND on every fresh loudness "hit",
 *       so repeated notes on the same pitch each get an arrow
 *     - a sound that carries on for HOLD_MIN_MS or longer with no new hit in it becomes a
 *       HOLD (press and keep holding until the voice stops); everything else is a tap
 *     - lane comes from pitch: low notes -> left ... high notes -> right
 *     - optionally smaller voice details (syllable / timbre changes): VOICE_DETAIL = true
 *   INSTRUMENTAL ARROWS (from instrumental.wav) are OFF by default, so the chart follows the voice only.
 *     - FILL (FILL_SILENT_GAPS = true): arrows on the beat in the stretches where the voice is silent
 *     - EXTRA (off by default): one arrow in the middle of long pauses between two voice arrows
 *     - lane comes from the sound of the hit: low (kick/bass) -> left ... high (hats) -> right
 *
 * Lane numbers match the game: 0=left 1=down 2=up 3=right.
 *
 * Usage:  javac MakeBeatmap.java
 *         java MakeBeatmap [voice.wav] [instrumental.wav] [beatmap.csv] [lowestNote]
 *
 *   For the player's voice just use the defaults. For a deeper voice (like the enemy) pass a
 *   lower "lowestNote", for example 36, so its low notes aren't thrown away.
 *
 * Tweak the settings below, re-run, and restart the game to change the chart.
 */
public class MakeBeatmap {

    // ---------------- settings: voice arrows ----------------
    static final int HOLD_MIN_MS = 450;       // an unbroken sound this long becomes a hold note
    static final int MIN_NOTE_MS = 180;       // ignore pitch blips shorter than this
    static final int MIN_SPACING_MS = 200;    // minimum time between two voice arrows (higher = fewer arrows)
    static final double ATTACK_STEP = 0.006;  // a loudness "hit" starts with a jump this big...
    static final double ATTACK_RISE = 0.02;   // ...and keeps rising by this much within ~30 ms
    static final int ATTACK_MIN_GAP_MS = 100; // hits closer together than this count as one
    static final int ATTACK_MERGE_MS = 80;    // a hit this close to a pitch change is the same note
    static final int RELEASE_GAP_MS = 100;    // a hold ends at least this long before the next note starts
    static final double VOICE_OFF_RMS = 0.03; // the voice counts as "stopped" below this level
    static int minMidi = 48;                  // lower pitches are tracking glitches, not singing (4th argument)

    static final boolean VOICE_DETAIL = false;          // also chart small syllable/timbre changes (more arrows)
    static final double VOICE_DETAIL_STRICTNESS = 0.0;  // higher = fewer of those, -0.3 = more

    // ---------------- settings: instrumental arrows ----------------
    static final boolean FILL_SILENT_GAPS = false; // true = add instrumental arrows where the voice is silent
    static final boolean EXTRA_ARROWS = false;     // instrumental arrows inside the singing parts
    static final int INTRO_START_MS = 2500;       // first arrow no earlier than this
    static final int VOICE_GAP_MARGIN_MS = 500;   // keep this far from the voice when filling silence
    static final int MIN_FILL_REGION_MS = 1500;   // only fill silent stretches at least this long
    static final int VOICE_BLOCK_JOIN_MS = 700;   // voice pauses shorter than this don't count as silence
    static final double ONSET_STRICTNESS = 0.6;   // higher = fewer instrumental arrows
    static final int FILL_MIN_GAP_MS = 350;       // min time between instrumental fill arrows
    static final int EXTRA_MIN_PAUSE_MS = 450;    // add an extra arrow in voice pauses at least this long
    static final int EXTRA_MAX_PAUSE_MS = 2500;   // (longer pauses are handled by the fill)
    static final int INSTRUMENTAL_OFFSET_MS = 0;  // instrumental arrows feel early? use + ; late? use -
    // -----------------------------------------------------------

    static class Note {
        int start, end, lane;
        double pitch;
        Note(int start, int end, double pitch) {
            this.start = start;
            this.end = end;
            this.pitch = pitch;
        }
    }

    /** Pitch track: one entry per 10 ms hop. f0 = 0 when unvoiced. */
    static class Track {
        double[] f0, conf, rms;
        double dt; // seconds per hop
    }

    /** A possible instrumental hit. */
    static class Hit {
        int ms;
        double strength, centroid;
    }

    // ---------- reading the WAV ----------

    /** Reads any PCM wav and returns the samples as a mono signal in -1..1. */
    static double[] loadMono(String path, int[] sampleRateOut) throws Exception {
        AudioInputStream in = AudioSystem.getAudioInputStream(new File(path));
        AudioFormat src = in.getFormat();
        AudioFormat pcm16 = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, src.getSampleRate(),
                16, src.getChannels(), src.getChannels() * 2, src.getSampleRate(), false);
        AudioInputStream converted = AudioSystem.getAudioInputStream(pcm16, in);

        byte[] bytes = converted.readAllBytes();
        int ch = pcm16.getChannels();
        int frames = bytes.length / (2 * ch);
        double[] mono = new double[frames];
        for (int f = 0; f < frames; f++) {
            double sum = 0;
            for (int c = 0; c < ch; c++) {
                int idx = (f * ch + c) * 2;
                short s = (short) ((bytes[idx] & 0xFF) | (bytes[idx + 1] << 8)); // little-endian
                sum += s / 32768.0;
            }
            mono[f] = sum / ch;
        }
        sampleRateOut[0] = (int) pcm16.getSampleRate();
        return mono;
    }

    // ---------- pitch tracking (voice) ----------

    static Track trackPitch(double[] x, int sr) {
        int hopMs = 10, win = 2048, fmin = 70, fmax = 1100;
        double thr = 0.15;

        int hop = sr * hopMs / 1000;
        int tauMin = sr / fmax, tauMax = sr / fmin;
        int n = (x.length - win - tauMax) / hop;

        Track t = new Track();
        t.f0 = new double[n];
        t.conf = new double[n];
        t.rms = new double[n];
        t.dt = (double) hop / sr;

        double[] d = new double[tauMax + 1];

        for (int i = 0; i < n; i++) {
            int base = i * hop;

            double energy = 0;
            for (int k = 0; k < win; k++) energy += x[base + k] * x[base + k];
            t.rms[i] = Math.sqrt(energy / win);
            if (t.rms[i] < 0.003) continue;

            // difference function, normalised as we go; stop at the first clear dip
            double cum = 0;
            int best = -1;
            double bestVal = Double.MAX_VALUE;
            int found = -1;
            double[] cmnd = new double[tauMax + 2];

            for (int tau = tauMin; tau <= tauMax; tau++) {
                double sum = 0;
                for (int k = 0; k < win; k++) {
                    double diff = x[base + k] - x[base + k + tau];
                    sum += diff * diff;
                }
                d[tau] = sum;
                cum += sum;
                cmnd[tau] = sum * tau / Math.max(cum, 1e-12);

                if (cmnd[tau] < bestVal) { bestVal = cmnd[tau]; best = tau; }

                if (cmnd[tau] < thr) {
                    // slide down to the bottom of this dip
                    int tt = tau;
                    while (tt + 1 <= tauMax) {
                        int nx = tt + 1;
                        double s2 = 0;
                        for (int k = 0; k < win; k++) {
                            double diff = x[base + k] - x[base + k + nx];
                            s2 += diff * diff;
                        }
                        double c2 = s2 * nx / Math.max(cum + s2, 1e-12);
                        if (c2 < cmnd[tt]) {
                            cum += s2;
                            cmnd[nx] = c2;
                            tt = nx;
                        } else {
                            break;
                        }
                    }
                    found = tt;
                    break;
                }
            }

            int chosen;
            if (found >= 0) {
                chosen = found;
            } else {
                chosen = best;
                if (bestVal > 0.4) continue; // no clear pitch here
            }
            t.conf[i] = 1 - cmnd[chosen];
            t.f0[i] = (double) sr / chosen;
        }
        return t;
    }

    // ---------- voice: turning the pitch track into notes ----------

    static List<Note> findNotes(Track t) {
        int n = t.rms.length;
        double[] q = new double[n];
        for (int i = 0; i < n; i++) {
            double midi = Double.NaN;
            if (t.f0[i] > 0 && t.conf[i] > 0.8 && t.rms[i] > 0.02) {
                midi = 69 + 12 * (Math.log(Math.max(t.f0[i], 1) / 440.0) / Math.log(2));
            }
            if (!Double.isNaN(midi) && midi < minMidi) midi = Double.NaN;
            q[i] = Double.isNaN(midi) ? Double.NaN : Math.rint(midi); // round to a semitone
        }

        // plateaus of one semitone value (tolerating 40 ms gaps)
        List<double[]> plateaus = new ArrayList<>(); // {startIdx, endIdx, pitch}
        int i = 0;
        while (i < n) {
            if (Double.isNaN(q[i])) { i++; continue; }
            double p = q[i];
            int j = i, gap = 0, k = i;
            while (k + 1 < n) {
                k++;
                if (q[k] == p) { j = k; gap = 0; }
                else if (Double.isNaN(q[k]) && gap < 4) { gap++; }
                else break;
            }
            plateaus.add(new double[]{i, j, p});
            i = j + 1;
        }

        List<Note> notes = new ArrayList<>();
        for (double[] pl : plateaus) {
            int a = (int) pl[0], b = (int) pl[1];
            if ((b - a) * t.dt * 1000 < 150) continue;
            int end = b;
            for (int m = a + 5; m <= b; m++) { // voice faded out inside this plateau
                if (t.rms[m] < VOICE_OFF_RMS) { end = m; break; }
            }
            notes.add(new Note((int) (a * t.dt * 1000), (int) (end * t.dt * 1000), pl[2]));
        }

        // join same-pitch pieces split by a tiny gap
        List<Note> merged = new ArrayList<>();
        for (Note nt : notes) {
            if (!merged.isEmpty()) {
                Note last = merged.get(merged.size() - 1);
                if (nt.pitch == last.pitch && nt.start - last.end < 120) {
                    last.end = nt.end;
                    continue;
                }
            }
            merged.add(nt);
        }
        return merged;
    }

    /** Turns the pitch track into the voice's notes (taps and holds), lanes not yet set. */
    static List<Note> buildChart(Track t) {
        int n = t.rms.length;
        double hopMs = t.dt * 1000;

        // 1. a note wherever the sung pitch changes
        TreeSet<Integer> starts = new TreeSet<>();
        for (Note p : findNotes(t)) {
            if (p.end - p.start >= MIN_NOTE_MS) starts.add(p.start);
        }
        List<Integer> events = new ArrayList<>(starts);

        // 2. a note on every fresh loudness hit (same pitch, new attack)
        List<Integer> attacks = new ArrayList<>();
        int lastAttack = -1_000_000;
        for (int i = 1; i < n - 2; i++) {
            if (t.rms[i] - t.rms[i - 1] > ATTACK_STEP && t.rms[i + 2] - t.rms[i - 1] > ATTACK_RISE) {
                int ms = (int) (i * t.dt * 1000);
                if (ms - lastAttack >= ATTACK_MIN_GAP_MS) {
                    attacks.add(ms);
                    lastAttack = ms;
                }
            }
        }
        for (int a : attacks) {
            int nearest = Integer.MAX_VALUE;
            for (int e : events) nearest = Math.min(nearest, Math.abs(a - e));
            if (nearest > ATTACK_MERGE_MS) events.add(a);
        }
        events.sort(null);

        // 3. keep a minimum gap between notes so it stays playable
        List<Integer> ev = new ArrayList<>();
        for (int e : events) {
            if (!ev.isEmpty() && e - ev.get(ev.size() - 1) < MIN_SPACING_MS) continue;
            ev.add(e);
        }

        // 4. pitch of each note (used to choose its lane)
        double[] midi = new double[n];
        for (int i = 0; i < n; i++) {
            double m = Double.NaN;
            if (t.f0[i] > 0 && t.conf[i] > 0.8 && t.rms[i] > 0.02) {
                m = 69 + 12 * (Math.log(Math.max(t.f0[i], 1) / 440.0) / Math.log(2));
            }
            midi[i] = (!Double.isNaN(m) && m < minMidi) ? Double.NaN : m;
        }
        double[] pitch = new double[ev.size()];
        for (int k = 0; k < ev.size(); k++) {
            int a = (int) (ev.get(k) / hopMs);
            List<Double> seg = new ArrayList<>();
            for (int i = a + 3; i < Math.min(a + 16, n); i++) {
                if (!Double.isNaN(midi[i])) seg.add(midi[i]);
            }
            if (seg.size() >= 3) {
                seg.sort(null);
                int s = seg.size();
                double median = (s % 2 == 1) ? seg.get(s / 2) : (seg.get(s / 2 - 1) + seg.get(s / 2)) / 2.0;
                pitch[k] = Math.rint(median);
            } else {
                pitch[k] = Double.NaN;
            }
        }
        for (int k = 0; k < pitch.length; k++) { // no clear pitch here: borrow a neighbour's
            if (!Double.isNaN(pitch[k])) continue;
            if (k > 0) {
                pitch[k] = pitch[k - 1];
            } else {
                for (int j = 1; j < pitch.length; j++) {
                    if (!Double.isNaN(pitch[j])) { pitch[k] = pitch[j]; break; }
                }
            }
        }

        // 5. a sound that carries on unbroken until the voice stops (or the next note) is a hold
        List<Note> notes = new ArrayList<>();
        for (int k = 0; k < ev.size(); k++) {
            int e = ev.get(k);
            int nxt = (k + 1 < ev.size()) ? ev.get(k + 1) : e + 5000;
            int a = (int) (e / hopMs);
            int end = nxt;
            int limit = Math.min(n, (int) (nxt / hopMs));
            for (int m = a + 5; m < limit; m++) {
                if (t.rms[m] < VOICE_OFF_RMS) { end = (int) (m * t.dt * 1000); break; }
            }
            end = Math.min(end, nxt - RELEASE_GAP_MS);
            if (end - e < HOLD_MIN_MS) end = e; // tap
            notes.add(new Note(e, end, pitch[k]));
        }
        return notes;
    }

    /** Low pitch -> lane 0 ... high pitch -> lane 3, balanced by how often each pitch occurs. */
    static void assignLanes(List<Note> notes) {
        TreeMap<Double, Integer> count = new TreeMap<>();
        for (Note nt : notes) count.merge(nt.pitch, 1, Integer::sum);

        TreeMap<Double, Integer> laneOf = new TreeMap<>();
        int total = notes.size();
        double before = 0;
        for (var e : count.entrySet()) {
            double middle = before + e.getValue() / 2.0;
            laneOf.put(e.getKey(), Math.min(3, (int) (4 * middle / total)));
            before += e.getValue();
        }
        for (Note nt : notes) nt.lane = laneOf.get(nt.pitch);
    }

    // ---------- instrumental: finding the hits ----------

    /** In-place radix-2 FFT. */
    static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            double wlr = Math.cos(ang), wli = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double wr = 1, wi = 0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j, v = i + j + len / 2;
                    double xr = re[v] * wr - im[v] * wi;
                    double xi = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - xr; im[v] = im[u] - xi;
                    re[u] += xr;        im[u] += xi;
                    double nwr = wr * wlr - wi * wli;
                    wi = wr * wli + wi * wlr;
                    wr = nwr;
                }
            }
        }
    }

    /**
     * Finds the moments where a track "hits" (spectral flux peaks between 30 Hz and 10 kHz).
     * Each hit also gets a brightness value (spectral centroid) used to pick its lane.
     */
    static List<Hit> findHits(double[] x, int sr, double strictness) {
        final int N = 1024, H = 512, ONSET_DELAY_FRAMES = 2; // a hit shows up ~2 hops after it really starts
        int nf = (x.length - N) / H;
        double dtf = (double) H / sr;

        double[] window = new double[N];
        for (int k = 0; k < N; k++) window[k] = 0.5 - 0.5 * Math.cos(2 * Math.PI * k / (N - 1));

        List<Integer> bins = new ArrayList<>();
        for (int k = 0; k <= N / 2; k++) {
            double f = (double) k * sr / N;
            if (f >= 30 && f < 10000) bins.add(k);
        }
        double[] log2f = new double[N / 2 + 1];
        for (int k : bins) log2f[k] = Math.log((double) k * sr / N) / Math.log(2);

        double[] strength = new double[nf - 1];
        double[] centroid = new double[nf - 1];
        double[] prev = new double[N / 2 + 1];
        double[] cur = new double[N / 2 + 1];
        double[] re = new double[N], im = new double[N];

        for (int i = 0; i < nf; i++) {
            for (int k = 0; k < N; k++) { re[k] = x[i * H + k] * window[k]; im[k] = 0; }
            fft(re, im);
            for (int k : bins) cur[k] = Math.log1p(10 * Math.hypot(re[k], im[k]));
            if (i > 0) {
                double sum = 0, csum = 0;
                for (int k : bins) {
                    double d = cur[k] - prev[k];
                    if (d > 0) { sum += d; csum += d * log2f[k]; }
                }
                strength[i - 1] = sum;
                centroid[i - 1] = sum > 0 ? csum / sum : 0;
            }
            double[] tmp = prev; prev = cur; cur = tmp;
        }

        // keep the local peaks that stand out from the last/next ~1.5 s
        int w = (int) (1.5 / dtf);
        List<Hit> hits = new ArrayList<>();
        for (int i = 3; i < strength.length - 3; i++) {
            double peak = strength[i];
            boolean isMax = true;
            for (int j = i - 3; j <= i + 3; j++) if (strength[j] > peak) { isMax = false; break; }
            if (!isMax) continue;

            int lo = Math.max(0, i - w), hi = Math.min(strength.length, i + w);
            double mean = 0;
            for (int j = lo; j < hi; j++) mean += strength[j];
            mean /= (hi - lo);
            double var = 0;
            for (int j = lo; j < hi; j++) var += (strength[j] - mean) * (strength[j] - mean);
            double std = Math.sqrt(var / (hi - lo));

            if (peak > mean + strictness * std) {
                Hit h = new Hit();
                h.ms = (int) ((i + ONSET_DELAY_FRAMES) * dtf * 1000) + INSTRUMENTAL_OFFSET_MS;
                h.strength = peak;
                h.centroid = centroid[i];
                hits.add(h);
            }
        }
        return hits;
    }

    /**
     * Adds smaller voice events (syllable / timbre changes that the pitch and loudness
     * checks missed) as extra taps, wherever the voice is sounding and there is room.
     */
    static List<Note> addVoiceDetail(List<Note> voiceNotes, Track t, List<Hit> voiceHits) {
        List<Note> all = new ArrayList<>(voiceNotes);
        List<Hit> strongestFirst = new ArrayList<>(voiceHits);
        strongestFirst.sort(Comparator.comparingDouble((Hit h) -> h.strength).reversed());

        for (Hit h : strongestFirst) {
            int idx = (int) ((h.ms + 20) / (t.dt * 1000));
            if (idx < 0 || idx >= t.rms.length || t.rms[idx] <= VOICE_OFF_RMS) continue; // voice not sounding

            boolean ok = true;
            Note previous = null;
            for (Note nt : all) {
                if (h.ms >= nt.start && h.ms <= nt.end + RELEASE_GAP_MS && nt.end > nt.start) { ok = false; break; } // inside a hold
                if (Math.abs(h.ms - nt.start) < MIN_SPACING_MS) { ok = false; break; }                             // too close
                if (nt.start <= h.ms && (previous == null || nt.start > previous.start)) previous = nt;
            }
            if (!ok || previous == null) continue;
            all.add(new Note(h.ms, h.ms, previous.pitch)); // same pitch as the note it sits in
        }
        all.sort(Comparator.comparingInt((Note nt) -> nt.start));
        return all;
    }

    /** Stretches (ms) where the voice is silent, with a margin, that the instrumental should fill. */
    static List<int[]> silentRegions(Track t, int songLengthMs) {
        List<double[]> blocks = new ArrayList<>();
        int n = t.rms.length;
        int i = 0;
        while (i < n) {
            if (t.rms[i] > VOICE_OFF_RMS) {
                int j = i;
                while (j + 1 < n && t.rms[j + 1] > VOICE_OFF_RMS) j++;
                double a = i * t.dt * 1000, b = j * t.dt * 1000;
                if (!blocks.isEmpty() && a - blocks.get(blocks.size() - 1)[1] < VOICE_BLOCK_JOIN_MS) {
                    blocks.get(blocks.size() - 1)[1] = b;
                } else {
                    blocks.add(new double[]{a, b});
                }
                i = j + 1;
            } else {
                i++;
            }
        }

        List<int[]> regions = new ArrayList<>();
        double prevEnd = INTRO_START_MS;
        boolean first = true;
        for (double[] b : blocks) {
            double s = prevEnd + (first ? 0 : VOICE_GAP_MARGIN_MS);
            double e = b[0] - VOICE_GAP_MARGIN_MS;
            if (e - s >= MIN_FILL_REGION_MS) regions.add(new int[]{(int) s, (int) e});
            prevEnd = b[1];
            first = false;
        }
        double s = prevEnd + VOICE_GAP_MARGIN_MS, e = songLengthMs - MIN_FILL_REGION_MS;
        if (e - s >= MIN_FILL_REGION_MS) regions.add(new int[]{(int) s, (int) e});
        return regions;
    }

    /** Instrumental arrows for the silent stretches: the strongest hits, kept FILL_MIN_GAP_MS apart. */
    static List<Hit> pickFill(List<Hit> hits, List<int[]> regions) {
        List<Hit> sorted = new ArrayList<>(hits);
        sorted.sort(Comparator.comparingDouble((Hit h) -> h.strength).reversed());
        List<Hit> taken = new ArrayList<>();
        for (Hit h : sorted) {
            boolean inside = false;
            for (int[] r : regions) if (h.ms >= r[0] && h.ms <= r[1]) { inside = true; break; }
            if (!inside) continue;
            boolean farEnough = true;
            for (Hit o : taken) if (Math.abs(o.ms - h.ms) < FILL_MIN_GAP_MS) { farEnough = false; break; }
            if (farEnough) taken.add(h);
        }
        taken.sort(Comparator.comparingInt(h -> h.ms));
        return taken;
    }

    /** One instrumental arrow in the middle of each long-ish pause between two voice taps. */
    static List<Hit> pickExtras(List<Note> voice, List<Hit> hits) {
        List<Hit> extras = new ArrayList<>();
        for (int k = 0; k + 1 < voice.size(); k++) {
            Note a = voice.get(k), b = voice.get(k + 1);
            if (a.end > a.start) continue; // don't add arrows while a hold is being held
            int gap = b.start - a.start;
            if (gap < EXTRA_MIN_PAUSE_MS || gap > EXTRA_MAX_PAUSE_MS) continue;
            double mid = (a.start + b.start) / 2.0;
            Hit best = null;
            for (Hit h : hits) {
                if (h.ms < a.start + 200 || h.ms > b.start - 200) continue;
                if (best == null || Math.abs(h.ms - mid) < Math.abs(best.ms - mid)) best = h;
            }
            if (best != null) extras.add(best);
        }
        return extras;
    }

    /** Balanced lanes for instrumental arrows: darkest sounds -> left ... brightest -> right. */
    static void assignHitLanes(List<Hit> hits, List<Note> out) {
        List<Hit> byBrightness = new ArrayList<>(hits);
        byBrightness.sort(Comparator.comparingDouble((Hit h) -> h.centroid).thenComparingInt(h -> h.ms));
        for (int r = 0; r < byBrightness.size(); r++) {
            Hit h = byBrightness.get(r);
            Note nt = new Note(h.ms, h.ms, 0);
            nt.lane = Math.min(3, 4 * r / byBrightness.size());
            out.add(nt);
        }
    }

    // ---------- main ----------

    public static void main(String[] args) throws Exception {
        String voicePath = args.length > 0 ? args[0] : "voice.wav";
        String instPath = args.length > 1 ? args[1] : "instrumental.wav";
        String out = args.length > 2 ? args[2] : "beatmap.csv";
        if (args.length > 3) minMidi = Integer.parseInt(args[3]);

        int[] sr = new int[1];
        System.out.println("Reading " + voicePath + " ...");
        double[] voice = loadMono(voicePath, sr);

        System.out.println("Tracking the voice pitch (this can take a little while) ...");
        Track track = trackPitch(voice, sr[0]);
        List<Note> voiceNotes = buildChart(track);
        int pitchAndLoudness = voiceNotes.size();
        if (VOICE_DETAIL) {
            voiceNotes = addVoiceDetail(voiceNotes, track, findHits(voice, sr[0], VOICE_DETAIL_STRICTNESS));
        }
        int detailCount = voiceNotes.size() - pitchAndLoudness;
        assignLanes(voiceNotes);

        List<Note> all = new ArrayList<>(voiceNotes);
        int fillCount = 0, extraCount = 0;

        try {
            System.out.println("Reading " + instPath + " ...");
            int[] sr2 = new int[1];
            double[] inst = loadMono(instPath, sr2);
            int songMs = (int) (inst.length * 1000L / sr2[0]);

            System.out.println("Finding the instrumental's hits ...");
            List<Hit> hits = findHits(inst, sr2[0], ONSET_STRICTNESS);
            List<Hit> fill = FILL_SILENT_GAPS ? pickFill(hits, silentRegions(track, songMs)) : new ArrayList<>();
            List<Hit> extras = EXTRA_ARROWS ? pickExtras(voiceNotes, hits) : new ArrayList<>();

            List<Hit> instrumentalArrows = new ArrayList<>(fill);
            instrumentalArrows.addAll(extras);
            assignHitLanes(instrumentalArrows, all);
            fillCount = fill.size();
            extraCount = extras.size();
        } catch (Exception e) {
            System.out.println("Could not use " + instPath + " (" + e + "), so the chart is voice only.");
        }

        all.sort(Comparator.comparingInt((Note nt) -> nt.start));

        try (PrintWriter w = new PrintWriter(out, "UTF-8")) {
            w.print("# lane,startMs,endMs   (lane: 0=left 1=down 2=up 3=right; endMs == startMs means a tap)\n");
            for (Note nt : all) {
                w.print(nt.lane + "," + nt.start + "," + nt.end + "\n");
            }
        }

        int holds = 0;
        int[] lanes = new int[4];
        for (Note nt : all) {
            if (nt.end > nt.start) holds++;
            lanes[nt.lane]++;
        }
        System.out.println(all.size() + " notes written to " + out + ": " + holds + " holds, "
                + (all.size() - holds) + " taps");
        System.out.println("  from the voice: " + voiceNotes.size() + " (" + detailCount + " of them small details)"
                + " | instrumental fill: " + fillCount + " | instrumental extras: " + extraCount);
        System.out.println("notes per lane (left, down, up, right): [" + lanes[0] + ", " + lanes[1] + ", "
                + lanes[2] + ", " + lanes[3] + "]");
        System.out.printf("first note at %.1fs, last at %.1fs%n",
                all.get(0).start / 1000.0, all.get(all.size() - 1).start / 1000.0);
    }
}
