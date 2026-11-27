import javax.sound.sampled.*; 
import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class RhythmGame extends JPanel implements Runnable {
    private static final int WIDTH = 960, HEIGHT = 600;   // landscape window
    private static final int LANES = 4, LANE_WIDTH = 100;
    private static final int FIELD_WIDTH = LANES * LANE_WIDTH;
    private static final int FIELD_X = WIDTH - FIELD_WIDTH - 40; // left edge of the arrow lanes (right side of the screen)
    private static final int HIT_Y = 500;
    private static final double SCROLL_SPEED = 0.45;  // pixels per millisecond (higher = faster arrows)
    private static final int ARROW_SIZE = 60;

    // Files (put them in the folder you run the game from)
    private static final String INSTRUMENTAL_FILE = "instrumental.wav";
    private static final String VOICE_FILE = "voice.wav";
    private static final String ENEMY_FILE = "enemy.wav";
    private static final String BEATMAP_FILE = "beatmap.csv";             // the player's arrows (from the voice)
    private static final String ENEMY_BEATMAP_FILE = "enemy_beatmap.csv"; // when the enemy's arrows light up

    // The enemy's arrows: a row of arrows under the character on the left (no lane lines)
    private static final int ENEMY_X = 40;                 // left edge of the enemy's arrow row
    private static final int ENEMY_SPACING = LANE_WIDTH;   // distance between the enemy's arrows
    private static final int ENEMY_FLASH_MS = 150;         // how long a short enemy note lights its arrow

    // Timing windows (ms)
    private static final int PERFECT_WINDOW = 50;
    private static final int GOOD_WINDOW = 150;
    private static final int MISS_AFTER = 160;          // note passes the hit line unpressed
    private static final int RELEASE_TOLERANCE = 150;   // may let go this early at the end of a hold

    // Scoring
    private static final int PERFECT_POINTS = 20;
    private static final int GOOD_POINTS = 10;
    private static final int MISS_PENALTY = 20;
    // Game over when the score drops to this value (or lower)
    private static final int GAME_OVER_SCORE = -1;

    // Lane order: A/LEFT, S/DOWN, W/UP, D/RIGHT
    // Rotation of a right-pointing arrow (screen coords: +angle = clockwise)
    private static final double[] LANE_ANGLES = {
        Math.PI,          // left
        Math.PI / 2,      // down
        -Math.PI / 2,     // up
        0                 // right
    };
    private static final Color[] LANE_COLORS = {
        new Color(255, 80, 160),   // left
        new Color(80, 200, 255),   // down
        new Color(120, 255, 120),  // up
        new Color(255, 200, 60)    // right
    };

    // Parsed chart: {lane, startMs, endMs}. endMs == startMs means a tap note.
    private final List<long[]> beatmap = new ArrayList<>();
    private long lastNoteEndMs = 0;

    // The enemy's chart: {lane, startMs, endMs}, sorted by time
    private final List<long[]> enemyChart = new ArrayList<>();
    private final boolean[] enemyLit = new boolean[LANES]; // which enemy arrows are lit right now

    // CopyOnWriteArrayList so the game thread, the Swing thread and the
    // menu buttons can all touch the list without ConcurrentModificationException
    private final List<Note> notes = new CopyOnWriteArrayList<>();
    private final boolean[] keyPressed = new boolean[LANES];
    private volatile int score = 0;
    private volatile boolean gameOver = false;
    private volatile boolean finished = false; // song ran to the end
    private volatile boolean paused = false;
    private volatile String lastJudgment = "";
    private boolean pauseKeyDown = false; // stops key-repeat from toggling pause rapidly

    private Clip instrumentalClip; // plays the whole time and acts as the master clock
    private Clip voiceClip;        // muted on a miss, audible after a correct hit
    private Clip enemyClip;        // the enemy's voice, always audible
    private boolean voiceMuted = false;
    private long fallbackStartTime;
    private long maxSongTimeSeen = 0; // furthest point the song has reached (used to detect the end)
    private long pauseStartTime; // only used when there is no audio clip

    private JButton playButton, resumeButton, resetButton, menuButton, quitButton;
    private JSlider volumeSlider;
    private volatile double volume = 1.0;   // 0.0 - 1.0, set by the volume slider
    private volatile boolean inMenu = true; // the main menu is showing (the game hasn't started)
    private int volumeLabelY = 0;

    public RhythmGame() {
        setPreferredSize(new Dimension(WIDTH, HEIGHT));
        setBackground(Color.BLACK);
        setLayout(null); // lets us place the menu buttons by hand
        setupKeyBindings();
        setupMenuButtons();
        loadBeatmap(BEATMAP_FILE);
        loadEnemyChart(ENEMY_BEATMAP_FILE);
        notes.addAll(createNotes());
        initAudio();
        updateMenu(); // starts on the main menu
    }

    // ---------- Setup ----------

    private void setupMenuButtons() {
        playButton = new JButton("Play");
        resumeButton = new JButton("Resume");
        resetButton = new JButton("Reset");
        menuButton = new JButton("Main Menu");
        quitButton = new JButton("Quit");

        for (JButton b : new JButton[]{playButton, resumeButton, resetButton, menuButton, quitButton}) {
            b.setFocusable(false); // keep Space/Enter from triggering buttons
            b.setFont(new Font("SansSerif", Font.BOLD, 16));
            b.setVisible(false);
            add(b);
        }

        playButton.addActionListener(e -> startGame());
        resumeButton.addActionListener(e -> resumeGame());
        resetButton.addActionListener(e -> resetGame());
        menuButton.addActionListener(e -> goToMenu());
        quitButton.addActionListener(e -> quitGame());

        // Volume slider (shared by the main menu and the pause menu)
        volumeSlider = new JSlider(0, 100, (int) Math.round(volume * 100));
        volumeSlider.setOpaque(false);
        volumeSlider.setFocusable(false); // the arrow keys belong to the game, not the slider
        volumeSlider.setVisible(false);
        volumeSlider.addChangeListener(e -> {
            setVolume(volumeSlider.getValue() / 100.0);
            repaint();
        });
        add(volumeSlider);
    }

    /** Shows the right buttons for the main menu / pause menu / end screen and lays them out. */
    private void updateMenu() {
        boolean ended = gameOver || finished;
        boolean showPause = paused && !ended && !inMenu;
        boolean showEnd = ended && !inMenu;

        playButton.setVisible(inMenu);
        resumeButton.setVisible(showPause);
        resetButton.setVisible(showPause || showEnd);
        menuButton.setVisible(showPause || showEnd);
        quitButton.setVisible(inMenu || showPause || showEnd);
        volumeSlider.setVisible(inMenu || showPause);

        int w = 160, h = 40, gap = 12;
        int x = (WIDTH - w) / 2;
        int y = inMenu ? 240 : HEIGHT / 2 - 10;
        for (JButton b : new JButton[]{playButton, resumeButton, resetButton, menuButton, quitButton}) {
            if (b.isVisible()) {
                b.setBounds(x, y, w, h);
                y += h + gap;
            }
        }
        volumeLabelY = y + 16;
        volumeSlider.setBounds(x, y + 22, w, 30);
        repaint();
    }

    private Clip openClip(String path) {
        try {
            File f = new File(path);
            System.out.println("Loading " + f.getAbsolutePath() + " (exists: " + f.exists() + ")");
            AudioInputStream in = AudioSystem.getAudioInputStream(f);
            Clip clip = AudioSystem.getClip();
            clip.open(in);
            return clip;
        } catch (Exception e) {
            System.out.println("Could not load " + path + ": " + e);
            return null;
        }
    }

    private void initAudio() {
        instrumentalClip = openClip(INSTRUMENTAL_FILE);
        voiceClip = openClip(VOICE_FILE);
        enemyClip = openClip(ENEMY_FILE);
        applyVolume();
        // the music starts when the player presses Play
    }

    /** Starts all the tracks together from the current clip positions. */
    private void startAudio() {
        if (instrumentalClip != null) instrumentalClip.start();
        if (voiceClip != null) voiceClip.start();
        if (enemyClip != null) enemyClip.start();
        if (instrumentalClip == null) fallbackStartTime = System.currentTimeMillis();
    }

    private void stopAudio() {
        if (instrumentalClip != null && instrumentalClip.isOpen()) instrumentalClip.stop();
        if (voiceClip != null && voiceClip.isOpen()) voiceClip.stop();
        if (enemyClip != null && enemyClip.isOpen()) enemyClip.stop();
    }

    private void rewindAudio() {
        if (instrumentalClip != null) instrumentalClip.setMicrosecondPosition(0);
        if (voiceClip != null) voiceClip.setMicrosecondPosition(0);
        if (enemyClip != null) enemyClip.setMicrosecondPosition(0);
    }

    private long getSongTimeMs() {
        if (instrumentalClip != null && instrumentalClip.isOpen()) {
            return instrumentalClip.getMicrosecondPosition() / 1000;
        }
        return System.currentTimeMillis() - fallbackStartTime;
    }

    /** Silences or restores the vocals without touching the instrumental. */
    private void setVoiceMuted(boolean muted) {
        if (voiceClip == null || voiceMuted == muted) return;
        voiceMuted = muted;
        applyVolume();
    }

    private void setVolume(double v) {
        volume = v;
        applyVolume();
    }

    /** Pushes the slider volume (and the voice mute) to both clips. */
    private void applyVolume() {
        setClipVolume(instrumentalClip, volume, false);
        setClipVolume(voiceClip, volume, voiceMuted);
        setClipVolume(enemyClip, volume, false); // the enemy is never muted
    }

    private void setClipVolume(Clip clip, double vol, boolean muted) {
        if (clip == null) return;
        try {
            boolean hasMute = clip.isControlSupported(BooleanControl.Type.MUTE);
            if (hasMute) {
                ((BooleanControl) clip.getControl(BooleanControl.Type.MUTE)).setValue(muted);
            }
            if (clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                FloatControl gain = (FloatControl) clip.getControl(FloatControl.Type.MASTER_GAIN);
                float db;
                if (vol <= 0.001 || (muted && !hasMute)) {
                    db = gain.getMinimum(); // silent
                } else {
                    db = (float) Math.max(gain.getMinimum(), Math.min(gain.getMaximum(), 20 * Math.log10(vol)));
                }
                gain.setValue(db);
            }
        } catch (Exception e) {
            System.out.println("Could not change volume: " + e);
        }
    }

    /** Keeps the vocal tracks locked to the instrumental if they drift apart. */
    private void syncVoice() {
        if (instrumentalClip == null || !instrumentalClip.isOpen()) return;
        long master = instrumentalClip.getMicrosecondPosition();
        syncClip(voiceClip, master);
        syncClip(enemyClip, master);
    }

    private void syncClip(Clip clip, long masterMicros) {
        if (clip == null || !clip.isOpen()) return;
        if (Math.abs(clip.getMicrosecondPosition() - masterMicros) > 50_000) {
            clip.setMicrosecondPosition(masterMicros);
        }
    }

    private void setupKeyBindings() {
       
        String[][] laneKeys = {
            {"A", "LEFT"},
            {"S", "DOWN"},
            {"W", "UP"},
            {"D", "RIGHT"}
        };

        InputMap im = getInputMap(WHEN_IN_FOCUSED_WINDOW);
        ActionMap am = getActionMap();

        for (int i = 0; i < LANES; i++) {
            final int lane = i;
            String pressAction = "press_" + i;
            String releaseAction = "release_" + i;

            for (String key : laneKeys[i]) {
                im.put(KeyStroke.getKeyStroke("pressed " + key), pressAction);
                im.put(KeyStroke.getKeyStroke("released " + key), releaseAction);
            }

            am.put(pressAction, new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    if (!keyPressed[lane]) {
                        keyPressed[lane] = true;
                        checkHit(lane);
                    }
                }
            });

            // Releasing only updates the key state; updateGame() decides whether a
            // hold note was let go too early.
            am.put(releaseAction, new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    keyPressed[lane] = false;
                }
            });
        }

        // P toggles the pause menu
        im.put(KeyStroke.getKeyStroke("pressed P"), "pause_press");
        im.put(KeyStroke.getKeyStroke("released P"), "pause_release");

        am.put("pause_press", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (!pauseKeyDown) {
                    pauseKeyDown = true;
                    togglePause();
                }
            }
        });
        am.put("pause_release", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                pauseKeyDown = false;
            }
        });
    }

    // ---------- Beatmap ----------

    /** Reads lines of "lane,startMs,endMs" (sorted by time). Returns null if the file can't be read. */
    private List<long[]> readChart(String path) {
        try {
            List<long[]> chart = new ArrayList<>();
            for (String line : Files.readAllLines(new File(path).toPath())) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(",");
                long lane = Long.parseLong(p[0].trim());
                long start = Long.parseLong(p[1].trim());
                long end = p.length > 2 ? Long.parseLong(p[2].trim()) : start;
                chart.add(new long[]{lane, start, Math.max(start, end)});
            }
            chart.sort((x, y) -> Long.compare(x[1], y[1]));
            System.out.println("Loaded " + chart.size() + " notes from " + path);
            return chart;
        } catch (Exception e) {
            System.out.println("Could not read " + path + " (" + e + ")");
            return null;
        }
    }

    /** The player's chart. Falls back to a plain beat if the file is missing. */
    private void loadBeatmap(String path) {
        beatmap.clear();
        List<long[]> chart = readChart(path);
        if (chart != null) {
            beatmap.addAll(chart);
        } else {
            System.out.println("Using a random fallback chart");
            double beatMs = 60000.0 / 130.0;
            for (int i = 0; i < 380; i++) {
                long t = 2000 + (long) (i * beatMs);
                beatmap.add(new long[]{(long) (Math.random() * LANES), t, t});
            }
        }
        lastNoteEndMs = 0;
        for (long[] b : beatmap) lastNoteEndMs = Math.max(lastNoteEndMs, b[2]);
    }

    /** The enemy's chart. If it is missing, the enemy's arrows just stay dark. */
    private void loadEnemyChart(String path) {
        enemyChart.clear();
        List<long[]> chart = readChart(path);
        if (chart != null) enemyChart.addAll(chart);
    }

    private List<Note> createNotes() {
        List<Note> list = new ArrayList<>();
        for (long[] b : beatmap) {
            list.add(new Note((int) b[0], b[1], b[2]));
        }
        return list;
    }

    // ---------- Game state ----------

    private void togglePause() {
        if (inMenu || gameOver || finished) return;
        if (paused) resumeGame(); else pauseGame();
    }

    private synchronized void pauseGame() {
        if (paused || gameOver || finished) return;
        paused = true;

        if (instrumentalClip != null && instrumentalClip.isOpen()) {
            stopAudio(); // stop() keeps the position, so start() resumes from here
        } else {
            pauseStartTime = System.currentTimeMillis();
        }
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private synchronized void resumeGame() {
        if (!paused) return;

        // Letting go of a key during the pause shouldn't cost the player a hold
        for (Note n : notes) {
            if (n.held && !keyPressed[n.lane]) notes.remove(n);
        }

        if (instrumentalClip != null && instrumentalClip.isOpen()) {
            startAudio();
        } else {
            // shift the start time so the paused period isn't counted
            fallbackStartTime += System.currentTimeMillis() - pauseStartTime;
        }
        paused = false;
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private synchronized void registerMiss() {
        score -= MISS_PENALTY;
        lastJudgment = "MISS";
        setVoiceMuted(true); // the vocals drop out, the instrumental keeps going
        if (score <= GAME_OVER_SCORE) {
            triggerGameOver();
        }
    }

    private void triggerGameOver() {
        gameOver = true;
        stopAudio();
        clearEnemy();
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private void triggerFinished() {
        finished = true;
        stopAudio();
        clearEnemy();
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private synchronized void resetGame() {
        score = 0;
        lastJudgment = "";
        gameOver = false;
        finished = false;
        paused = false;

        notes.clear();
        notes.addAll(createNotes());
        maxSongTimeSeen = 0;
        clearEnemy();

        setVoiceMuted(false);
        stopAudio();
        rewindAudio();
        startAudio();
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private void quitGame() {
        if (instrumentalClip != null) { instrumentalClip.stop(); instrumentalClip.close(); }
        if (voiceClip != null) { voiceClip.stop(); voiceClip.close(); }
        if (enemyClip != null) { enemyClip.stop(); enemyClip.close(); }
        System.exit(0);
    }

    /** Play button on the main menu. */
    private void startGame() {
        inMenu = false;
        resetGame(); // fresh chart, score 0, music from the start
    }

    /** Back to the main menu: stop the music and get everything ready for a new game. */
    private synchronized void goToMenu() {
        stopAudio();
        rewindAudio();
        score = 0;
        lastJudgment = "";
        gameOver = false;
        finished = false;
        paused = false;
        notes.clear();
        notes.addAll(createNotes());
        maxSongTimeSeen = 0;
        clearEnemy();
        setVoiceMuted(false);
        inMenu = true;
        SwingUtilities.invokeLater(this::updateMenu);
    }

    private synchronized void checkHit(int lane) {
        if (inMenu || gameOver || finished || paused) return;

        long currentTime = getSongTimeMs();
        for (Note n : notes) {
            if (n.lane == lane && !n.held) {
                long timeDiff = Math.abs(n.startMs - currentTime);
                if (timeDiff <= GOOD_WINDOW) {
                    boolean perfect = timeDiff <= PERFECT_WINDOW;
                    score += perfect ? PERFECT_POINTS : GOOD_POINTS;
                    lastJudgment = perfect ? "PERFECT!" : "GOOD";
                    setVoiceMuted(false); // a correct press brings the vocals back

                    if (n.isHold()) {
                        n.held = true;    // keep the note until the hold is finished
                    } else {
                        notes.remove(n);
                    }
                    return;
                }
            }
        }
    }

    @Override
    public void run() {
        long lastTime = System.nanoTime();
        double nsPerTick = 1_000_000_000.0 / 60.0;
        double delta = 0;

        while (true) {
            long now = System.nanoTime();
            delta += (now - lastTime) / nsPerTick;
            lastTime = now;

            while (delta >= 1) {
                updateGame();
                delta--;
            }
            repaint();
            Toolkit.getDefaultToolkit().sync();
        }
    }

    private synchronized void updateGame() {
        if (inMenu || gameOver || finished || paused) return;

        syncVoice();
        long currentTime = getSongTimeMs();
        updateEnemy(currentTime);

        for (Note n : notes) {
            n.y = HIT_Y - (int) ((n.startMs - currentTime) * SCROLL_SPEED);
            n.tailY = HIT_Y - (int) ((n.endMs - currentTime) * SCROLL_SPEED);

            if (n.held) {
                if (currentTime >= n.endMs) {
                    // held all the way to the end of the sound
                    notes.remove(n);
                    lastJudgment = "HOLD!";
                } else if (!keyPressed[n.lane]) {
                    if (currentTime >= n.endMs - RELEASE_TOLERANCE) {
                        notes.remove(n);          // let go right at the end: fine
                        lastJudgment = "HOLD!";
                    } else {
                        notes.remove(n);          // let go too early: the voice cuts out
                        registerMiss();
                        if (gameOver) return;
                    }
                }
            } else if (currentTime - n.startMs > MISS_AFTER) {
                notes.remove(n);                  // never pressed
                registerMiss();
                if (gameOver) return;
            }
        }

        // Song over: wait for the instrumental to play out, even after the last arrow
        if (songHasEnded(currentTime)) {
            triggerFinished();
        }
    }

    /** Lights up the enemy's arrows while the enemy "sings" them. */
    private void updateEnemy(long currentTime) {
        boolean[] lit = new boolean[LANES];
        for (long[] n : enemyChart) {
            if (n[1] > currentTime) break; // sorted by time: nothing later has started yet
            long until = Math.max(n[2], n[1] + ENEMY_FLASH_MS);
            if (currentTime <= until) lit[(int) n[0]] = true;
        }
        System.arraycopy(lit, 0, enemyLit, 0, LANES);
    }

    private void clearEnemy() {
        java.util.Arrays.fill(enemyLit, false);
    }

    /** True once the instrumental has played to its end. */
    private boolean songHasEnded(long currentTime) {
        maxSongTimeSeen = Math.max(maxSongTimeSeen, currentTime);

        if (instrumentalClip != null && instrumentalClip.isOpen()) {
            long lengthMs = instrumentalClip.getMicrosecondLength() / 1000;
            if (currentTime >= lengthMs - 50) return true;
            // or the clip stopped by itself after really playing (we are not paused here)
            return maxSongTimeSeen > 1000 && !instrumentalClip.isRunning();
        }
        // no audio loaded: fall back to the chart's last note
        return notes.isEmpty() && currentTime > lastNoteEndMs + 1500;
    }

    // ---------- Drawing ----------

    /**
     * Builds an arrow pointing RIGHT, centered on (0,0), then rotates it
     * by the given angle. Reused for notes and the hit-line receptors.
     */
    private Shape createArrow(double size, double angle) {
        double h = size / 2;      // half size
        double shaft = size / 6;  // half thickness of the shaft

        Path2D.Double p = new Path2D.Double();
        p.moveTo(h, 0);            // tip
        p.lineTo(0, -h);           // top of head
        p.lineTo(0, -shaft);
        p.lineTo(-h, -shaft);      // tail top
        p.lineTo(-h, shaft);       // tail bottom
        p.lineTo(0, shaft);
        p.lineTo(0, h);            // bottom of head
        p.closePath();

        return AffineTransform.getRotateInstance(angle).createTransformedShape(p);
    }

    /** Draws an arrow at (cx, cy). */
    private void drawArrow(Graphics2D g2, int lane, int cx, int cy, boolean filled, Color color) {
        Shape arrow = createArrow(ARROW_SIZE, LANE_ANGLES[lane]);
        AffineTransform old = g2.getTransform();
        g2.translate(cx, cy);

        if (filled) {
            g2.setColor(color);
            g2.fill(arrow);
            g2.setColor(Color.WHITE);
            g2.setStroke(new BasicStroke(2f));
            g2.draw(arrow);
        } else {
            g2.setColor(color);
            g2.setStroke(new BasicStroke(3f));
            g2.draw(arrow);
        }
        g2.setTransform(old);
    }

    /** Draws the long bar behind a hold note, from its head up to its tail. */
    private void drawHoldTail(Graphics2D g2, Note n) {
        int cx = FIELD_X + n.lane * LANE_WIDTH + LANE_WIDTH / 2;
        int bottom = n.held ? HIT_Y : n.y;   // a held note sticks to the hit line while it shrinks
        int top = n.tailY;
        if (bottom < top || top > HEIGHT + 30 || bottom < -30) return;

        Color c = LANE_COLORS[n.lane];
        g2.setColor(n.held ? new Color(c.getRed(), c.getGreen(), c.getBlue(), 230)
                           : new Color(c.getRed(), c.getGreen(), c.getBlue(), 120));
        g2.fillRoundRect(cx - 12, top, 24, bottom - top, 12, 12);
        g2.setColor(n.held ? Color.WHITE : c);
        g2.setStroke(new BasicStroke(2f));
        g2.drawRoundRect(cx - 12, top, 24, bottom - top, 12, 12);
    }

    /**
     * The left side of the screen is reserved for the character.
     * Draw the character asset here. The free space is x = 0 .. FIELD_X and y = 0 .. HEIGHT.
     */
    private void drawCharacterArea(Graphics2D g2) {
        // intentionally blank for now
    }

    /**
     * The enemy's arrows: a row on the left, under the character, with no lane lines.
     * An arrow shows its color while the enemy is singing it, and is a dim outline otherwise.
     */
    private void drawEnemyArrows(Graphics2D g2) {
        for (int i = 0; i < LANES; i++) {
            int cx = ENEMY_X + i * ENEMY_SPACING + ENEMY_SPACING / 2;
            if (enemyLit[i]) {
                drawArrow(g2, i, cx, HIT_Y, true, LANE_COLORS[i]);
            } else {
                drawArrow(g2, i, cx, HIT_Y, false, LANE_COLORS[i].darker());
            }
        }
    }

    private void drawCentered(Graphics2D g2, String text, int centerX, int y) {
        FontMetrics fm = g2.getFontMetrics();
        g2.drawString(text, centerX - fm.stringWidth(text) / 2, y);
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g;
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        if (inMenu) {
            drawMainMenu(g2); // the buttons and slider are child components painted on top
            return;
        }

        String[] labels = {"A / ←", "S / ↓", "W / ↑", "D / →"};

        // Draw lanes, key feedback & lane labels
        g2.setFont(new Font("SansSerif", Font.BOLD, 14));
        drawCharacterArea(g2); // left side: reserved for the character
        drawEnemyArrows(g2);   // the enemy's arrows, under the character

        for (int i = 0; i < LANES; i++) {
            int left = FIELD_X + i * LANE_WIDTH;
            if (keyPressed[i]) {
                // lane lights up in its own arrow color
                Color laneColor = LANE_COLORS[i];
                g2.setColor(new Color(laneColor.getRed(), laneColor.getGreen(), laneColor.getBlue(), 40));
                g2.fillRect(left, 0, LANE_WIDTH, HEIGHT);
            }
            g2.setStroke(new BasicStroke(1f));
            g2.setColor(Color.DARK_GRAY);
            g2.drawLine(left, 0, left, HEIGHT);

            g2.setColor(Color.GRAY);
            drawCentered(g2, labels[i], left + LANE_WIDTH / 2, HIT_Y + 50);
        }
        g2.setStroke(new BasicStroke(1f));
        g2.setColor(Color.DARK_GRAY);
        g2.drawLine(FIELD_X + FIELD_WIDTH, 0, FIELD_X + FIELD_WIDTH, HEIGHT); // right edge of the lanes

        // Hit line receptors: hollow arrows that light up when the key is held
        for (int i = 0; i < LANES; i++) {
            int cx = FIELD_X + i * LANE_WIDTH + LANE_WIDTH / 2;
            if (keyPressed[i]) {
                drawArrow(g2, i, cx, HIT_Y, true, LANE_COLORS[i]);
            } else {
                drawArrow(g2, i, cx, HIT_Y, false, LANE_COLORS[i].darker());
            }
        }

        // Hold tails first, so the arrow heads are drawn on top of them
        for (Note n : notes) {
            if (n.isHold()) drawHoldTail(g2, n);
        }

        // Arrow heads (a held note's head stays on the hit line)
        for (Note n : notes) {
            int headY = n.held ? HIT_Y : n.y;
            if (headY >= -30 && headY <= HEIGHT + 30) {
                int cx = FIELD_X + n.lane * LANE_WIDTH + LANE_WIDTH / 2;
                drawArrow(g2, n.lane, cx, headY, true, LANE_COLORS[n.lane]);
            }
        }

        g2.setColor(Color.WHITE);
        g2.setFont(new Font("SansSerif", Font.BOLD, 18));
        g2.drawString("Score: " + score, FIELD_X + 15, 30);
        g2.drawString(lastJudgment, FIELD_X + 15, 55);

        g2.setFont(new Font("SansSerif", Font.PLAIN, 11));
        g2.setColor(Color.LIGHT_GRAY);
        g2.drawString("P: Pause", WIDTH - 60, 20);

        // Pause / game over / finished overlay (menu buttons are child components, so they stay on top)
        if (paused || gameOver || finished) {
            g2.setColor(new Color(0, 0, 0, 190));
            g2.fillRect(0, 0, WIDTH, HEIGHT);

            g2.setFont(new Font("SansSerif", Font.BOLD, 40));
            if (gameOver || finished) {
                g2.setColor(gameOver ? Color.RED : Color.CYAN);
                drawCentered(g2, gameOver ? "GAME OVER" : "SONG COMPLETE", WIDTH / 2, HEIGHT / 2 - 70);
                g2.setColor(Color.WHITE);
                g2.setFont(new Font("SansSerif", Font.BOLD, 20));
                drawCentered(g2, "Final score: " + score, WIDTH / 2, HEIGHT / 2 - 35);
            } else {
                g2.setColor(Color.WHITE);
                drawCentered(g2, "PAUSED", WIDTH / 2, HEIGHT / 2 - 50);
            }
            if (volumeSlider.isVisible()) drawVolumeLabel(g2);
        }
    }

    private void drawMainMenu(Graphics2D g2) {
        g2.setColor(Color.WHITE);
        g2.setFont(new Font("SansSerif", Font.BOLD, 48));
        drawCentered(g2, "Quantum Melody", WIDTH / 2, 110);

        for (int i = 0; i < LANES; i++) {
            drawArrow(g2, i, WIDTH / 2 + (int) ((i - 1.5) * 80), 175, true, LANE_COLORS[i]);
        }

        g2.setFont(new Font("SansSerif", Font.PLAIN, 13));
        g2.setColor(Color.LIGHT_GRAY);
        drawCentered(g2, "A / S / W / D or arrow keys  |  P to pause", WIDTH / 2, HEIGHT - 30);
        drawVolumeLabel(g2);
    }

    private void drawVolumeLabel(Graphics2D g2) {
        g2.setColor(Color.WHITE);
        g2.setFont(new Font("SansSerif", Font.BOLD, 14));
        drawCentered(g2, "Volume: " + volumeSlider.getValue() + "%", WIDTH / 2, volumeLabelY);
    }

    private static class Note {
        final int lane;
        final long startMs, endMs;   // endMs == startMs for a tap note
        int y = -50, tailY = -50;
        volatile boolean held = false; // hold note whose head was hit and is being held

        Note(int lane, long startMs, long endMs) {
            this.lane = lane;
            this.startMs = startMs;
            this.endMs = endMs;
        }

        boolean isHold() {
            return endMs > startMs;
        }
    }

    public static void main(String[] args) {
        JFrame frame = new JFrame("Quantum Melody");
        RhythmGame game = new RhythmGame();
        frame.add(game);
        frame.pack();
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
        new Thread(game).start();
    }
}
