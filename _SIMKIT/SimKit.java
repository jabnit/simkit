// SimKit.java -- SimKit 0.3 -- STAR-CCM+ 2402 and later, Windows 10/11 and Linux RHEL 7/9.
//
// Helper macro for STAR-CCM+ projects. It adds these tools to the normal STAR-CCM+ workflow:
//   * Save as new run. A project is one folder. Each run is a folder R<nnn>_<name>/ with R<nnn>_<name>.sim,
//     run.txt (name, based on, comment, status), submit/ (scripts, logs) and the files returned by the cluster.
//     The run number is also stored in the simulation (p_simkit_run), so a returned copy under any name still
//     identifies its run. Run folders may be grouped in sub-folders.
//   * Run on cluster, Tracker, Names, Reports, Mesh study and Calculators (lib/generic/SimKitCalc.java).
//   Ctrl+S saves the open file as usual.
// The kit root is the folder of this file (found with resolvePath), with lib/, config/ and buttons/ below it.
// No environment variable or path setting is needed. Projects can be anywhere.
// buttons/SimKit_<Tool>.java are toolbar macros that run one tool without the menu (see buttons/README.txt).
// The SimKit window is modeless and the macro returns at once. Tools run in a background thread, so the model
// stays usable while a tool runs.
// Batch test run: SIMKIT_ACTION=<action> starccm+ -batch SimKit.java <sim> (actions in runBatch).
//
// STAR-CCM+ calls that differ between releases run inside try/catch and log "n/a (<reason>)" instead of failing.
// SimKit writes only inside the project folder (Fs.guard), never inside the kit, and deletes no files.
// In the simulation it deletes only reports and plots the user deletes in Reports, after a confirmation.
package macro;

import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.GridLayout;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.table.DefaultTableModel;

import star.base.neo.*;
import star.base.report.*;
import star.common.*;
import star.meshing.*;
import star.vis.*;

// Some calls are deprecated in 2606 but are needed for 2402. The warnings are suppressed so that STAR-CCM+ does
// not open its Compile tab each time the macro is played.
@SuppressWarnings({"deprecation", "unchecked", "rawtypes"})
public class SimKit extends StarMacro {

  // =====================================================================================================
  // Constants and tools
  // =====================================================================================================

  static final String VERSION = "SimKit 0.3";

  /** Kit files relative to the kit root, with '/' as separator on every OS. */
  static final String CONFIG_DIR = "config", VERSION_FILE = "VERSION.txt", CALC_MACRO = "lib/generic/SimKitCalc.java";

  /** Tools: button title, line under the button, tooltip. Toolbar buttons pass the enum name in simkit.tool. */
  enum Tool {
    SAVE("Save as new run\u2026", "Copy as the next run, from this one",
        "Saves the next run of the project (R008_<name>.sim) from this one; the open file is kept. No project yet: creates one"),
    CLUSTER("Run on cluster", "Submit with bsub",
        "Saves the file and submits it with the team's bsub command (config/cluster.csv), in a terminal. Linux only"),
    TRACKER("Tracker", "Runs, status, comments", "Runs of the project: status, comments, based on, family tree"),
    NAMES("Names", "Prefixes, rules, default names",
        "Type prefixes on boundaries and part surfaces, report and plot names, default names. Proposes names and renames the ticked objects."),
    REPORTS("Reports", "Existing, by object, predefined",
        "Edit, rename and delete the reports and plots of the simulation; create reports by object (quantities x statistics); create the predefined team reports (mass balance, p, T, wall heat, y+, Courant, divergence set)"),
    HEAT("Heat map", "Heat flows between regions",
        "Reads the heat flows between regions, walls, inlets and outlets and writes a web page: map, Sankey graph, table, export"),
    MESH("Mesh study", "Mesh levels", "Coarse / medium / fine levels as runs, for a mesh sensitivity check (GCI)"),
    CALC("Calculators", "y+, Re, time step, GCI ...", "Boundary values, y+ and prism layers, time step, dimensionless numbers, GCI");

    final String title, sub, help;

    Tool(String title, String sub, String help) {
      this.title = title;
      this.sub = sub;
      this.help = help;
    }

    /** Tool for a toolbar button argument: the enum name, or the numeric id used by older button macros. null if unknown. */
    static Tool of(String t) {
      if (t == null) return null;
      String k = t.trim().toUpperCase(Locale.ROOT);
      switch (k) {
        case "2": return SAVE;
        case "5": return CALC;
        case "7": return TRACKER;
        case "10": return REPORTS;
        case "12": return MESH;
        case "15": return CLUSTER;
        default:
          for (Tool x : values()) if (x.name().equals(k)) return x;
          return null;
      }
    }
  }

  // =====================================================================================================
  // State, entry point, batch actions
  // =====================================================================================================

  Simulation sim;

  Log log;

  boolean gui;

  volatile List<String> cadNotes = new ArrayList<>();   // 3D-CAD warnings shown in Names, read with the rows

  @Override
  public void execute() {
    int preloaded = preloadOwnClasses(getClass());   // must run first, see preloadOwnClasses
    sim = getActiveSimulation();
    log = new Log(sim);
    Fs.ROOT = Paths.get(resolvePath(".")).toAbsolutePath().normalize();   // this file is <root>/SimKit.java
    String batchReason = Env.headlessReason();
    gui = batchReason == null;
    log.line(VERSION + " | kit " + Fs.kit() + " | " + (gui ? "interactive" : "batch: " + batchReason)
        + " | classes preloaded: " + preloaded);
    Tool direct = Env.directTool();   // set by a toolbar button macro (buttons/SimKit_<Tool>.java)
    if (direct != null) {
      if (gui) {   // in a background thread, so the macro ends and STAR-CCM+ stays usable while the tool window is open
        Thread t = new Thread(() -> runTool(direct), "SimKit " + direct.title);
        t.setDaemon(true);
        t.start();
      } else {
        runBatchTool(direct);
      }
      return;
    }
    if (!gui) {
      runBatch();
      return;
    }
    openWindow();
    log.line("SimKit window open (it floats next to STAR-CCM+; the model stays free to use).");
  }

  /** STAR-CCM+ deletes the compiled class files of a macro when execute() returns, but the SimKit windows stay open.
   *  All classes of this macro are therefore loaded now. Returns the number of classes loaded, or -1 on failure. */
  static int preloadOwnClasses(Class<?> self) {
    try {
      java.nio.file.Path dir = java.nio.file.Paths.get(self.getProtectionDomain().getCodeSource().getLocation().toURI());
      String pkg = self.getPackage() == null ? "" : self.getPackage().getName();
      if (!pkg.isEmpty()) dir = dir.resolve(pkg.replace('.', '/'));
      String simple = self.getSimpleName();
      int n = 0;
      try (java.nio.file.DirectoryStream<java.nio.file.Path> ds = java.nio.file.Files.newDirectoryStream(dir, simple + "*.class")) {
        for (java.nio.file.Path f : ds) {
          String fn = f.getFileName().toString();
          String cn = fn.substring(0, fn.length() - 6);
          if (!cn.equals(simple) && !cn.startsWith(simple + "$")) continue;
          Class.forName((pkg.isEmpty() ? "" : pkg + ".") + cn, false, self.getClassLoader());
          n++;
        }
      }
      return n;
    } catch (Throwable t) {
      return -1;
    }
  }

  /** Runs the test action given by -Dsimkit.action or the environment variable SIMKIT_ACTION. */
  void runBatch() {
    String action = Env.action();
    log.line("batch action: " + (action.isEmpty() ? "(none)" : action));
    try {
      switch (action) {
        case "reports": {   // creates the standard reports and saves the sim in place
          CaseInfo c = requireCase();
          toolStandardReports();
          sim.saveState(Fs.guard(c.simFile).toString());
          log.line("saved " + c.simFile);
          break;
        }
        case "names": logNames(); testNames(); break;   // testNames works in memory, not saved
        case "chttest": testCht(); break;   // solid region and interface built in memory, not saved
        case "cadnames": logCad(); break;   // logs the 3D-CAD bodies and their check
        case "cadtest": testCad(); break;   // model built in memory, not saved
        case "objtest": testObjReports(); break;   // in memory, not saved
        case "presubmit": for (String[] k : preSubmitChecks()) log.line("pre-submit " + k[0] + "  " + k[1]); break;
        case "heatmap": toolHeatMap(); break;   // all regions, reference temperature of the coldest inlet
        case "tracker": toolTracker(); break;
        case "opensim": testOpenSim(); break;   // Open in STAR-CCM+ of the tracker
        case "saverun": toolSave(); break;   // next run with the same name, no dialog
        case "studytest": testStudy(); break;   // starts a project, saves a run and prepares a submission without bsub
        case "meshstudy": toolMeshStudy(); break;   // meshes the levels coarse (2) and medium (1)
        case "meshparams": {   // parametrizes the mesh without prism layers and saves the sim in place
          CaseInfo c = requireCase();
          toolParametrizeMesh();
          sim.saveState(Fs.guard(c.simFile).toString());
          log.line("saved " + c.simFile);
          break;
        }
        default:
          log.line(action.isEmpty() ? "no action set (SIMKIT_ACTION): nothing done" : "unknown action '" + action + "': nothing done");
      }
    } catch (Cancel c) {
      log.line("stopped: " + c.getMessage());
    } catch (Throwable t) {
      log.line("ERROR: " + reason(t));
    }
  }

  /** Toolbar button in batch mode. Only the Tracker runs without a dialog. */
  void runBatchTool(Tool id) {
    log.line("button " + id.title + " (batch)");
    try {
      if (id == Tool.TRACKER) toolTracker();
      else log.line(id.title + " needs the STAR-CCM+ window: nothing done in batch");
    } catch (Cancel c) {
      log.line("stopped: " + c.getMessage());
    } catch (Throwable t) {
      log.line("ERROR: " + reason(t));
    }
  }

  /** Outcome of the last tool, shown on the status line and by Details. */
  volatile String summary;                         // set by the tool through result()
  volatile String lastText, lastTitle;             // log text of the last tool
  volatile String lastStatus;

  volatile int lastLevel;                          // 0 done, 1 cancelled or items skipped, 2 error

  /** System property holding the title of the running tool. It is shared by every play of the macro, because each
   *  play loads its own copy of the SimKit classes. */
  static final String RUNNING_KEY = "simkit.running";

  /** Runs one tool. Failures are logged and not thrown. Only one tool runs at a time: while another one runs, its
   *  window comes to the front and nothing else is done. */
  void runTool(Tool id) {
    Object other = System.getProperties().putIfAbsent(RUNNING_KEY, id.title);
    if (other != null) {
      Ui.frontSheet();
      lastLevel = 1;
      lastStatus = other + " is open. Close it first.";
      log.line("SimKit: " + lastStatus);
      return;
    }
    try {
      runToolNow(id);
    } finally {
      System.getProperties().remove(RUNNING_KEY, id.title);
    }
  }

  void runToolNow(Tool id) {
    log.take();
    summary = null;
    log.line("=== " + id.title + " ===");
    String stop = null;
    boolean error = false;
    try {
      switch (id) {
        case SAVE: toolSave(); break;
        case CLUSTER: toolSubmit(); break;
        case TRACKER: toolTracker(); break;
        case NAMES: toolNames(); break;
        case REPORTS: toolReports(); break;
        case MESH: toolMeshStudy(); break;
        case HEAT: toolHeatMap(); break;
        case CALC: toolCalc(); break;
        default: log.line("unknown tool " + id);
      }
    } catch (Cancel c) {
      stop = c.getMessage() == null ? "" : c.getMessage();
      log.line("cancelled" + (stop.isEmpty() ? "" : ": " + stop));
    } catch (Throwable t) {
      error = true;
      stop = reason(t);
      log.line("ERROR: " + stop + "  (tool stopped; see the lines above for what was done)");
    }
    String text = log.take();
    lastTitle = id.title + "  -  " + simName();
    lastText = text;
    boolean skipped = text.contains(": n/a (");
    if (error) {
      lastLevel = 2;
      lastStatus = id.title + " stopped: " + Fmt.cut(stop, 90);
    } else if (stop != null) {
      lastLevel = 1;
      lastStatus = "Cancelled: " + id.title + (stop.isEmpty() ? "" : "  -  " + Fmt.cut(stop, 90));
    } else {
      lastLevel = skipped ? 1 : 0;
      lastStatus = "Done: " + (summary != null ? summary : id.title) + (skipped ? "  (some items skipped: Details)" : "");
    }
    if (id != Tool.CALC && error) Ui.showText(lastTitle, text);
  }

  /** Shows the outcome of the last tool on the status line, amber when cancelled or items were skipped, red on error. */
  void showStatus() {
    if (statusLine == null) return;
    statusLine.setText(lastStatus == null ? "Ready" : lastStatus);
    statusLine.setToolTipText(lastStatus);
    statusLine.setForeground(lastLevel == 2 ? new java.awt.Color(0xB0, 0x20, 0x20)
        : lastLevel == 1 ? new java.awt.Color(0x8A, 0x5A, 0x00) : new java.awt.Color(0x2E, 0x6B, 0x2E));
    if (detailsButton != null) detailsButton.setEnabled(lastText != null);
  }

  /** Sets the one-line outcome of the running tool for the status line. */
  void result(String s) {
    summary = s;
  }

  // =====================================================================================================
  // Menu window
  // =====================================================================================================

  /** System property holding the open SimKit window, so that a new play can close it. */
  static final String WINDOW_KEY = "simkit.window";

  final List<JButton> toolButtons = new ArrayList<>();

  volatile boolean busy;

  /** Columns of the main window: section title and its tools. */
  static final Object[][] SECTIONS = {
      {"Runs", new Tool[] {Tool.SAVE, Tool.CLUSTER, Tool.TRACKER}},
      {"Set-up", new Tool[] {Tool.NAMES, Tool.REPORTS, Tool.MESH}},
      {"Tools", new Tool[] {Tool.HEAT, Tool.CALC}}};

  JLabel headTitle, headSub, headPath, statusLine;

  JButton detailsButton;

  final Map<Tool, JButton> buttonById = new HashMap<>();

  /** Opens the modeless SimKit window and returns at once. A window left by an earlier play is closed first, as it
   *  may belong to another simulation. */
  void openWindow() {
    Object old = System.getProperties().get(WINDOW_KEY);
    if (old instanceof java.awt.Window) ((java.awt.Window) old).dispose();
    final JDialog d = buildWindow();
    d.setLocationRelativeTo(Ui.owner());
    Env.track(d);
    d.addWindowListener(new java.awt.event.WindowAdapter() {
      @Override public void windowClosed(java.awt.event.WindowEvent e) {
        if (System.getProperties().get(WINDOW_KEY) == d) System.getProperties().remove(WINDOW_KEY);
      }
    });
    System.getProperties().put(WINDOW_KEY, d);
    d.setVisible(true);
    refreshNamesCount();
  }

  /** Builds the main window without showing it. */
  JDialog buildWindow() {
    final JDialog d = new JDialog(Ui.owner(), "SimKit  -  " + simName(), java.awt.Dialog.ModalityType.MODELESS);
    d.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
    JPanel root = new JPanel(new BorderLayout(0, 12));
    root.setBorder(BorderFactory.createEmptyBorder(14, 16, 10, 16));
    root.setBackground(java.awt.Color.WHITE);

    JPanel head = new JPanel(new GridLayout(0, 1, 0, 2));
    head.setOpaque(false);
    headTitle = new JLabel();
    headTitle.setFont(headTitle.getFont().deriveFont(Font.BOLD, 18f));
    headSub = new JLabel();
    headSub.setFont(headSub.getFont().deriveFont(Font.PLAIN, 13f));
    headPath = new JLabel();
    headPath.setFont(headPath.getFont().deriveFont(Font.PLAIN, 11f));
    headPath.setForeground(java.awt.Color.GRAY);
    head.add(headTitle);
    head.add(headSub);
    head.add(headPath);
    refreshHeader();
    root.add(head, BorderLayout.NORTH);

    JPanel cols = new JPanel(new GridLayout(1, SECTIONS.length, 14, 0));
    cols.setOpaque(false);
    for (Object[] sec : SECTIONS) {
      JPanel col = new JPanel();
      col.setOpaque(false);
      col.setLayout(new javax.swing.BoxLayout(col, javax.swing.BoxLayout.Y_AXIS));
      JLabel t = new JLabel(((String) sec[0]).toUpperCase(Locale.ROOT));
      t.setFont(t.getFont().deriveFont(Font.BOLD, 11f));
      t.setForeground(new java.awt.Color(0x55, 0x66, 0x77));
      t.setAlignmentX(0f);
      col.add(t);
      col.add(javax.swing.Box.createVerticalStrut(4));
      javax.swing.JSeparator line = new javax.swing.JSeparator();
      line.setAlignmentX(0f);
      line.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, 2));
      col.add(line);
      for (Tool id : (Tool[]) sec[1]) {
        col.add(javax.swing.Box.createVerticalStrut(8));
        JButton b = new JButton(id.title);
        b.setFont(b.getFont().deriveFont(Font.BOLD, 13f));
        b.setAlignmentX(0f);
        b.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, 32));
        b.setPreferredSize(new java.awt.Dimension(190, 32));
        wire(b, id);
        col.add(b);
        JLabel sub = new JLabel(id.sub);
        if (id == Tool.NAMES) namesSub = sub;
        sub.setFont(sub.getFont().deriveFont(Font.PLAIN, 11f));
        sub.setForeground(java.awt.Color.GRAY);
        sub.setAlignmentX(0f);
        sub.setBorder(BorderFactory.createEmptyBorder(2, 4, 0, 0));
        col.add(sub);
      }
      col.add(javax.swing.Box.createVerticalGlue());
      cols.add(col);
    }
    root.add(cols, BorderLayout.CENTER);

    statusLine = new JLabel("Ready");
    statusLine.setForeground(java.awt.Color.GRAY);
    JButton close = new JButton("Close");
    close.addActionListener(e -> d.dispose());
    JPanel right = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 0));
    right.setOpaque(false);
    detailsButton = new JButton("Details");
    detailsButton.setToolTipText("Full text of the last tool (it is also in the STAR-CCM+ Output window)");
    detailsButton.setEnabled(lastText != null);
    detailsButton.addActionListener(e -> { if (lastText != null) Ui.showText(lastTitle, lastText); });
    right.add(detailsButton);
    right.add(close);
    JPanel south = new JPanel(new BorderLayout());
    south.setOpaque(false);
    south.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, new java.awt.Color(0xDD, 0xDD, 0xDD)),
        BorderFactory.createEmptyBorder(8, 0, 0, 0)));
    south.add(statusLine, BorderLayout.WEST);
    south.add(right, BorderLayout.EAST);
    root.add(south, BorderLayout.SOUTH);
    refreshHeader();
    d.setContentPane(root);
    d.pack();
    return d;
  }

  /** Header lines: run and iteration, project and comment, file path. */
  void refreshHeader() {
    if (headTitle == null) return;
    String path = sessionPath();
    CaseInfo c = caseOrNull();
    if (c != null) {
      Map<String, String> r = readIdentity(c);
      headTitle.setText("<html>" + (c.label.isEmpty() ? "Run " + c.caseId : html(c.label) + "&nbsp;&nbsp;<font color='#6B7580'>" + c.caseId + "</font>")
          + "<font color='#6B7580'>&nbsp;&nbsp;\u00B7&nbsp;&nbsp;iteration " + currentIteration() + "</font></html>");
      headTitle.setForeground(java.awt.Color.BLACK);
      String note = r.getOrDefault("comment", "");
      headSub.setText("Project " + c.caseDir.getFileName() + (r.getOrDefault("based_on", "").isEmpty() ? "" : "  \u00B7  based on "
          + r.get("based_on")) + (note.isEmpty() ? "" : "  \u00B7  " + Md.plain(note)));
      headPath.setText(path);
    } else {
      headTitle.setText("No project");
      headTitle.setForeground(new java.awt.Color(0x8A, 0x5A, 0x00));
      headSub.setText("Save as new run creates one (this simulation becomes R001).");
      headPath.setText(path.isEmpty() ? "(simulation not saved yet)" : path);
    }
  }

  void wire(JButton b, Tool id) {
    buttonById.put(id, b);
    b.setToolTipText(id.help);
    b.addActionListener(e -> startTool(id));
    toolButtons.add(b);
  }

  JLabel namesSub;                      // sub-label of the Names button, shows the count of names to fix
  volatile boolean namesCounting, namesCountOff;

  /** Counts the names to fix in a background thread and shows the count under the Names button. Skipped while a
   *  tool runs. A count that fails or takes more than 5 s turns the count off for this session. */
  void refreshNamesCount() {
    if (namesSub == null || namesCountOff || namesCounting || busy || !gui) return;
    namesCounting = true;
    Thread w = new Thread(() -> {
      long t0 = System.currentTimeMillis();
      int n;
      log.mute.set(Boolean.TRUE);
      try {
        n = 0;
        for (NameRow x : nameRows()) if (x.problem) n++;
      } catch (Throwable t) {
        n = -1;
      } finally {
        log.mute.set(Boolean.FALSE);
      }
      final int k = n;
      final boolean slow = System.currentTimeMillis() - t0 > 5000;
      javax.swing.SwingUtilities.invokeLater(() -> {
        namesCounting = false;
        if (k < 0 || slow) namesCountOff = true;
        boolean show = k > 0 && !slow;
        namesSub.setText(show ? plural(k, "name to fix", "names to fix") : Tool.NAMES.sub);
        namesSub.setForeground(show ? Ui.AMBER : java.awt.Color.GRAY);
      });
    }, "SimKit name count");
    w.setDaemon(true);
    w.start();
  }

  /** Runs a tool in a background thread so STAR-CCM+ stays responsive. One tool at a time. */
  void startTool(Tool id) {
    if (busy) return;
    busy = true;
    for (JButton b : toolButtons) b.setEnabled(false);
    if (statusLine != null) statusLine.setText("Running: " + id.title + " ...  (STAR-CCM+ stays usable)");
    Thread t = new Thread(() -> {
      try {
        runTool(id);
      } finally {
        javax.swing.SwingUtilities.invokeLater(() -> {
          busy = false;
          for (JButton b : toolButtons) b.setEnabled(true);
          refreshHeader();
          showStatus();
          refreshNamesCount();
        });
      }
    }, "SimKit " + id.title);
    t.setDaemon(true);
    t.start();
  }

  String simName() {
    try { return sim.getPresentationName(); } catch (Throwable t) { return "?"; }
  }

  String sessionPath() {
    try {
      String p = sim.getSessionPath();
      return p == null ? "" : p;
    } catch (Throwable t) {
      return "";
    }
  }

  // =====================================================================================================
  // Project and runs
  // =====================================================================================================

  /** A run of a project. caseDir is the project folder, caseId is R007, nnn is 7, label is the run name, simFile is
   *  the file as named (the run file or a copy returned by the cluster). */
  static final class CaseInfo {
    String caseId, label = "";
    int nnn;
    Path caseDir, simFile;

    String simBase() { return simFile.getFileName().toString().replaceFirst("\\.sim$", ""); }
    Path identityFile() { return runRecord(caseDir, nnn); }
  }

  /** Run of the open simulation. Throws Cancel with the remedy when there is none. */
  CaseInfo requireCase() {
    CaseInfo r = runOrNull();
    if (r != null) return r;
    throw new Cancel(sessionPath().isEmpty() ? "the simulation has not been saved yet: use Save as new run first"
        : "this needs a run of a project: use Save as new run first");
  }

  CaseInfo caseOrNull() { return runOrNull(); }

  static final String STUDY_FILE = "simkit_project.txt", OLD_STUDY_FILE = "simkit_study.txt", P_RUN = "p_simkit_run", P_FROM = "p_simkit_from",
      P_FROM_IT = "p_simkit_from_iteration", ITER_SEP = "_iter_";

  static final Pattern RUN_FILE = Pattern.compile("^R([0-9]{3,4})(?:_([A-Za-z0-9][A-Za-z0-9_-]{0,39}?))?(?:(?:_iter_|@)[^/\\\\]*)?\\.sim$");

  /** Run name for the file name. Spaces become _; allowed are letters, digits, _ and -, up to 40 characters. */
  static String runName(String typed) {
    String n = typed == null ? "" : typed.trim().replaceAll("\\s+", "_");
    if (n.isEmpty()) throw new Cancel("Name the run (e.g. finer_mesh).");
    if (!n.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,39}") || n.contains("_iter_") || n.endsWith("_")) {
      throw new Cancel("Name: letters, digits, _ and - only (40 max).");
    }
    return n;
  }

  /** The name part of a run file (R007_finer_mesh_iter_05000.sim -> finer_mesh), or "". */
  static String nameOf(String file) {
    Matcher m = RUN_FILE.matcher(file == null ? "" : file.substring(file.lastIndexOf('/') + 1));
    return m.matches() && m.group(2) != null ? m.group(2) : "";
  }

  static String runId(int n) { return String.format(Locale.ROOT, "R%03d", n); }

  /** Folder levels searched for run.txt and .sim files below a project, e.g. a run folder in a group folder or a job
   *  folder in a run folder. The same limit applies when searching upwards from a file. */
  static final int SCAN_DEPTH = 6;

  /** The project folder holding a file (up to SCAN_DEPTH folders above it), or null. */
  static Path studyDirOf(Path file) {
    Path d = file.toAbsolutePath().normalize().getParent();
    for (int k = 0; d != null && k < SCAN_DEPTH; k++, d = d.getParent()) if (isStudy(d)) return d;
    return null;
  }

  /** The open simulation as a run of its project, or null. The number comes from p_simkit_run, else from the file name. */
  CaseInfo runOrNull() {
    String p = sessionPath();
    if (p.isEmpty()) return null;
    Path f = Paths.get(p).toAbsolutePath().normalize();
    Path st = studyDirOf(f);
    if (st == null) return null;
    int n = -1;
    try {
      ScalarGlobalParameter q = findParam(P_RUN);
      if (q != null) n = (int) Math.round(q.getQuantity().getValue());
    } catch (Throwable t) { /* number from the file name */ }
    Matcher m = RUN_FILE.matcher(f.getFileName().toString());
    if (n <= 0 && m.matches()) n = Integer.parseInt(m.group(1));
    if (n <= 0) return null;
    CaseInfo c = new CaseInfo();
    c.caseId = runId(n);
    c.nnn = n;
    c.label = m.matches() && m.group(2) != null ? m.group(2) : "";
    if (c.label.isEmpty()) c.label = readIdentity(runRecord(st, n)).getOrDefault("name", "");
    c.caseDir = st;
    c.simFile = f;
    Fs.allow(st);
    return c;
  }

  static final Pattern RUN_DIR = Pattern.compile("^R([0-9]{3,4})(?:_.*)?$");

  static final String RUN_TXT = "run.txt";

  static boolean isStudy(Path dir) {
    return dir != null && (Files.isRegularFile(dir.resolve(STUDY_FILE)) || Files.isRegularFile(dir.resolve(OLD_STUDY_FILE)));
  }

  /** The project file: simkit_project.txt, or simkit_study.txt in older projects. */
  static Path studyFile(Path dir) {
    return Files.isRegularFile(dir.resolve(OLD_STUDY_FILE)) && !Files.isRegularFile(dir.resolve(STUDY_FILE)) ? dir.resolve(OLD_STUDY_FILE)
        : dir.resolve(STUDY_FILE);
  }

  /** run.txt of every run by run number, anywhere below the project. Older projects keep them in record/R<nnn>.txt. */
  static Map<Integer, Path> runRecords(Path study) {
    Map<Integer, Path> out = new TreeMap<>();
    for (Path f : Fs.list(study.resolve("record"), "R*.txt")) {
      Matcher x = Pattern.compile("^R([0-9]{3,4})\\.txt$").matcher(f.getFileName().toString());
      if (x.matches()) out.put(Integer.parseInt(x.group(1)), f);
    }
    out.putAll(Scan.of(study).records);
    return out;
  }

  /** run.txt of a run, or record/R<nnn>.txt when the run has no run folder. */
  static Path runRecord(Path study, int run) {
    Path f = runRecords(study).get(run);
    return f != null ? f : study.resolve("record").resolve(runId(run) + ".txt");
  }

  /** Cached walk of a project for run.txt and .sim files. The tracker reads them several times per refresh and a walk
   *  of a network share is slow. Writes by SimKit clear the cache; changes by others show after MAX_AGE_MS. */
  static final class Scan {
    static final long MAX_AGE_MS = 10_000;
    static final Map<String, Scan> CACHE = new HashMap<>();
    final long at = System.currentTimeMillis();
    final Map<Integer, Path> records = new TreeMap<>();
    final Map<Integer, List<Path>> files = new TreeMap<>();

    static synchronized Scan of(Path study) {
      String k = Fs.key(study);
      Scan c = CACHE.get(k);
      if (c != null && System.currentTimeMillis() - c.at < MAX_AGE_MS) return c;
      c = new Scan();
      final Scan sc = c;
      try (java.util.stream.Stream<Path> w = Files.walk(study, SCAN_DEPTH)) {
        w.forEach(p -> {
          Path fn = p.getFileName();
          if (fn == null || p.getParent() == null) return;
          String n = fn.toString();
          if (n.equals(RUN_TXT)) {
            Matcher m = RUN_DIR.matcher(p.getParent().getFileName().toString());
            if (m.matches()) sc.records.put(Integer.parseInt(m.group(1)), p);
          } else if (n.endsWith(".sim") && !p.toString().contains(".simkit") && !p.getParent().getFileName().toString().equals("submit")) {
            Matcher m = RUN_FILE.matcher(n);
            if (m.matches()) sc.files.computeIfAbsent(Integer.parseInt(m.group(1)), x -> new ArrayList<>()).add(p);
          }
        });
      } catch (IOException | java.io.UncheckedIOException e) { /* keep what was read */ }
      for (List<Path> l : sc.files.values()) {   // oldest first; at equal time (a copy keeps its date) by iteration
        l.sort((x, y) -> {
          int d = Long.compare(mtime(x), mtime(y));
          return d != 0 ? d : Double.compare(iterNum(x.getFileName().toString()), iterNum(y.getFileName().toString()));
        });
      }
      CACHE.put(k, c);
      return c;
    }

    /** Clears the cache for the projects holding p, or all when p is null. */
    static synchronized void clear(Path p) {
      if (p == null) { CACHE.clear(); return; }
      String k = Fs.key(p);
      CACHE.keySet().removeIf(s -> k.equals(s) || k.startsWith(s + java.io.File.separator));
    }
  }

  /** Reserved run numbers, one file R<nnn>.txt per number with user and time. Files are never removed. */
  static final String RUN_NUMBERS = ".simkit/run_numbers";

  /** Next free run number, above all records, run files and reserved numbers. */
  static int nextRun(Path study) {
    int max = 0;
    for (int n : runRecords(study).keySet()) max = Math.max(max, n);
    for (int n : studyFiles(study).keySet()) max = Math.max(max, n);
    for (Path f : Fs.list(Fs.inDir(study, RUN_NUMBERS), "R*.txt")) {
      Matcher m = Pattern.compile("^R([0-9]{3,4})\\.txt$").matcher(f.getFileName().toString());
      if (m.matches()) max = Math.max(max, Integer.parseInt(m.group(1)));
    }
    return max + 1;
  }

  /** Reserves the next free run number. CREATE_NEW is exclusive on local disks, SMB and NFS, so two users saving at
   *  the same time get different numbers. A number reserved by a failed save stays used and leaves a gap. */
  static int takeRun(Path study) throws IOException {
    Path dir = Fs.inDir(study, RUN_NUMBERS);
    Files.createDirectories(Fs.guard(dir));
    for (int n = nextRun(study), k = 0; k < 50; n++, k++) {
      Path f = dir.resolve(runId(n) + ".txt");
      try {
        Files.write(Fs.guard(f), ("taken_by=" + Env.user() + "\ntaken=" + Fmt.iso() + "\n").getBytes(StandardCharsets.UTF_8),
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        Scan.clear(study);
        return n;
      } catch (FileAlreadyExistsException taken) {
        Scan.clear(study);   // taken by another save, scan again
      }
    }
    throw new IOException("no free run number found in " + study + " (50 tries)");
  }

  /** The R<nnn>_... folder with run.txt above a file, or null when the file is not in a run folder. */
  static Path runDirOf(Path file) {
    Path d = file.toAbsolutePath().normalize().getParent();
    for (int k = 0; d != null && k < SCAN_DEPTH; k++, d = d.getParent()) {
      if (isStudy(d)) return null;
      if (Files.isRegularFile(d.resolve(RUN_TXT)) && RUN_DIR.matcher(d.getFileName().toString()).matches()) return d;
    }
    return null;
  }

  /** Group folder of the run of a file, relative to the project; "" when the run folder is directly in the project. */
  static String groupOf(Path study, Path file) {
    Path d = runDirOf(file);
    if (d == null || d.getParent() == null || Fs.same(d.getParent(), study)) return "";
    return study.relativize(d.getParent()).toString().replace('\\', '/');
  }

  /** Run number from a tracker ID (the part after .v), or -1. */
  static int runOf(String versionId) {
    try { return Integer.parseInt(verOf(versionId)); } catch (NumberFormatException e) { return -1; }
  }

  /** Project file keys plus the run.txt keys of every run as <key>_v<nnn>. */
  static Map<String, String> identityOf(Path dir, String caseId) {
    Map<String, String> m = readIdentity(studyFile(dir));
    for (Map.Entry<Integer, Path> rf : runRecords(dir).entrySet()) {
      String v = String.format(Locale.ROOT, "%03d", rf.getKey());
      for (Map.Entry<String, String> e : readIdentity(rf.getValue()).entrySet()) m.put(e.getKey() + "_v" + v, e.getValue());
    }
    return m;
  }

  /** Every .sim of a project by run number, the run file and returned copies anywhere below the project, oldest first. */
  static Map<Integer, List<Path>> studyFiles(Path study) {
    Map<Integer, List<Path>> out = new TreeMap<>();
    for (Map.Entry<Integer, List<Path>> e : Scan.of(study).files.entrySet()) out.put(e.getKey(), new ArrayList<>(e.getValue()));
    return out;
  }

  static long mtime(Path p) {
    try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0; }
  }

  static double iterNum(String file) {
    String it = iterOf(file);
    try { return it.isEmpty() ? -1 : Double.parseDouble(it); } catch (NumberFormatException e) { return -1; }
  }

  /** Iteration or time in a file name written by a run (R007_x_iter_05000.sim or @05000), or "". */
  static String iterOf(String file) {
    Matcher m = Pattern.compile("(?:_iter_|@)([0-9.eE+-]+?)(?:-[0-9_]+)?\\.sim$").matcher(file);
    return m.find() ? m.group(1).replaceFirst("^0+(?=[0-9])", "") : "";
  }

  // =====================================================================================================
  // Run records (key=value files)
  // =====================================================================================================

  /** Reads a run.txt or simkit_project.txt. A missing file gives an empty map. */
  static Map<String, String> readIdentity(CaseInfo c) { return readIdentity(c.identityFile()); }

  static Map<String, String> readIdentity(Path file) {
    Map<String, String> kv = new LinkedHashMap<>();
    try {
      for (String line : Fs.read(file).split("\\r?\\n")) {
        int i = line.indexOf('=');
        if (i > 0 && !line.startsWith("#")) kv.put(line.substring(0, i).trim(), idDecode(line.substring(i + 1).trim()));
      }
    } catch (IOException e) {
      // no file yet
    }
    return kv;
  }

  /** Encodes a value for one line of run.txt. Text with line breaks is stored as "ml:" plus the lines joined by \n,
   *  with a backslash written as \\. */
  static String idEncode(String v) {
    if (v == null) return "";
    String s = v.replace("\r\n", "\n").replace('\r', '\n');
    if (s.indexOf('\n') < 0 && !s.startsWith("ml:")) return Fmt.oneLine(s);
    s = s.replace('\t', ' ').replaceAll("[ ]+\n", "\n").replaceAll("^\n+|\n+$", "");
    if (s.indexOf('\n') < 0 && !s.startsWith("ml:")) return s.trim();
    return "ml:" + s.replace("\\", "\\\\").replace("\n", "\\n");
  }

  static String idDecode(String v) {
    if (v == null || !v.startsWith("ml:")) return v;
    StringBuilder sb = new StringBuilder();
    for (int i = 3; i < v.length(); i++) {
      char ch = v.charAt(i);
      if (ch == '\\' && i + 1 < v.length()) {
        char nx = v.charAt(++i);
        sb.append(nx == 'n' ? '\n' : nx);
      } else {
        sb.append(ch);
      }
    }
    return sb.toString();
  }

  /** Text of a run.txt or simkit_project.txt for these keys and values. */
  static String identityText(Map<String, String> kv) {
    StringBuilder sb = new StringBuilder("# SimKit record -- written by " + VERSION + "\n");
    for (Map.Entry<String, String> e : kv.entrySet()) sb.append(e.getKey()).append('=').append(idEncode(e.getValue())).append('\n');
    return sb.toString();
  }

  /** Sets one key in a run.txt ("comment_v007" sets comment of R007) or in the project file. The file is read just
   *  before writing so that edits by others to other keys are kept. */
  static void setIdentityKey(Path dir, String caseId, String key, String value) throws IOException {
    Matcher m = Pattern.compile("^([a-z]+)_v([0-9]+)$").matcher(key);
    Path f = m.matches() ? runRecord(dir, Integer.parseInt(m.group(2))) : studyFile(dir);
    Map<String, String> id = readIdentity(f);
    id.put(m.matches() ? m.group(1) : key, value == null ? "" : value);
    Fs.write(f, identityText(id));
  }

  // =====================================================================================================
  // Simulation values and SimKit parameters
  // =====================================================================================================

  int currentIteration() {
    try { return sim.getSimulationIterator().getCurrentIteration(); } catch (Throwable t) { return 0; }
  }

  double physicalTime() {
    try { return sim.getSolution().getPhysicalTime(); } catch (Throwable t) { return 0; }
  }

  /** Implicit unsteady solver, or null for steady or unknown. */
  ImplicitUnsteadySolver unsteadySolver() {
    try {
      for (Object s : sim.getSolverManager().getObjects()) if (s instanceof ImplicitUnsteadySolver) return (ImplicitUnsteadySolver) s;
    } catch (Throwable t) { /* steady or unknown */ }
    return null;
  }

  /** Cell count of all regions from a temporary element count report, which is removed again. null if n/a. */
  String cellCount() {
    ElementCountReport r = null;
    try {
      r = sim.getReportManager().createReport(ElementCountReport.class);
      r.getParts().setObjects(sim.getRegionManager().getRegions());
      return Fmt.num(r.getReportMonitorValue());
    } catch (Throwable t) {
      log.na("cell count", t);
      return null;
    } finally {
      if (r != null) try { sim.getReportManager().removeObjects(r); } catch (Throwable t) { /* left in the tree */ }
    }
  }

  /** {fluid cells, solid cells} of all regions from a temporary element count report; null if n/a or no cells.
   *  If the split fails, all cells count as fluid. */
  double[] cellSplit() {
    List<Region> fluid = new ArrayList<>(), solid = new ArrayList<>();
    for (Region r : sim.getRegionManager().getRegions()) (isSolid(r) ? solid : fluid).add(r);
    double[] out = new double[2];
    ElementCountReport r = null;
    try {
      r = sim.getReportManager().createReport(ElementCountReport.class);
      if (!fluid.isEmpty()) {
        r.getParts().setObjects(fluid);
        out[0] = r.getReportMonitorValue();
      }
      if (!solid.isEmpty()) {
        r.getParts().setObjects(solid);
        out[1] = r.getReportMonitorValue();
      }
    } catch (Throwable t) {
      String all = cellCount();
      try { out = new double[] {all == null ? 0 : Fmt.parse(all), 0}; } catch (Throwable x) { out = new double[2]; }
    } finally {
      if (r != null) try { sim.getReportManager().removeObjects(r); } catch (Throwable t) { /* left in the tree */ }
    }
    return out[0] + out[1] > 0 ? out : null;
  }

  /** A number from the cluster settings; def if missing or not a number. */
  static double cfgNum(Map<String, String> cfg, String key, double def) {
    try { return Double.parseDouble(cfg.getOrDefault(key, "").trim()); } catch (Throwable t) { return def; }
  }

  /** Weighted cell count for the CPU suggestion, fluid + solid_cell_weight * solid. NaN if unknown. */
  static double effectiveCells(Map<String, String> cfg, double[] cells) {
    if (cells == null) return Double.NaN;
    double w = cfgNum(cfg, "solid_cell_weight", 0.3);
    if (w < 0) w = 0.3;
    return cells[0] + w * cells[1];
  }

  /** {suggested CPUs, 1 if capped by cpus_max}, or null without cells or with cells_per_cpu <= 0. Below 1.5 CPUs the
   *  result is 1, below 16 it is rounded to at least 2, above that to a multiple of cpu_step. Nodes are shared, so
   *  there is no rounding to whole nodes. */
  static int[] suggestCpus(Map<String, String> cfg, double[] cells) {
    double eff = effectiveCells(cfg, cells), cpc = cfgNum(cfg, "cells_per_cpu", 50000);
    if (Double.isNaN(eff) || eff <= 0 || cpc <= 0) return null;
    double raw = eff / cpc;
    int step = (int) Math.round(cfgNum(cfg, "cpu_step", 8));
    if (step < 1) step = 8;
    long k = raw < 1.5 ? 1 : raw < 16 ? Math.max(2, Math.round(raw)) : Math.max(step, Math.round(raw / step) * step);
    int max = (int) cfgNum(cfg, "cpus_max", 0);
    if (max > 0 && k > max) return new int[] {max, 1};
    return new int[] {(int) Math.min(k, 99999), 0};
  }

  /** 50000 -> "50 000". */
  static String grouped(double v) {
    return String.format(Locale.ROOT, "%,d", Math.round(v)).replace(',', ' ');
  }

  void setParam(String name, double v) {
    ScalarGlobalParameter p = findParam(name);
    if (p == null) p = newParam(name, null, v, null);
    p.getQuantity().setValue(v);
  }

  ScalarGlobalParameter findParam(String name) {
    GlobalParameterManager m = sim.get(GlobalParameterManager.class);
    ScalarGlobalParameter p = findParamIn(m.getObjects(), name, 0);
    if (p == null) {   // in a parameter group such as PARAM_FOLDER
      try { p = findParamIn(m.getGroupsManager().getObjects(), name, 0); } catch (Throwable t) { /* no folders */ }
    }
    return p;
  }

  static ScalarGlobalParameter findParamIn(Collection<?> objs, String name, int depth) {
    for (Object o : objs) {
      if (o instanceof ScalarGlobalParameter && name.equals(nm(o))) return (ScalarGlobalParameter) o;
      if (depth < 5 && o instanceof star.base.neo.ClientServerObjectManager) {
        ScalarGlobalParameter p = findParamIn(((star.base.neo.ClientServerObjectManager<?>) o).getObjects(), name, depth + 1);
        if (p != null) return p;
      }
    }
    return null;
  }

  static final String PARAM_FOLDER = "SimKit run tracking";

  /** Moves the SimKit parameters (run number, based on, iteration) into one group of the Parameters node. */
  void groupTracking() {
    List<Object> ps = new ArrayList<>();
    for (String n : new String[] {P_RUN, P_FROM, P_FROM_IT}) {
      ScalarGlobalParameter p = findParam(n);
      if (p != null) ps.add(p);
    }
    toFolder(sim.get(GlobalParameterManager.class), PARAM_FOLDER, ps);
  }

  /** New scalar parameter, dimensionless (dim == null) or a length in the given units. */
  ScalarGlobalParameter newParam(String name, String dim, double value, Object units) {
    ScalarGlobalParameter p = (ScalarGlobalParameter) sim.get(GlobalParameterManager.class)
        .createGlobalParameter(ScalarGlobalParameter.class, "Scalar");
    p.setPresentationName(name);
    if ("length".equals(dim)) {
      try { p.setDimensions(Dimensions.Builder().length(1).build()); }
      catch (Throwable t) { log.na("dimensions of " + name, t); }
      if (units instanceof Units) {
        try { p.getQuantity().setUnits((Units) units); }
        catch (Throwable t) { log.na("units of " + name, t); }
      }
    }
    p.getQuantity().setValue(value);
    return p;
  }

  // =====================================================================================================
  // Save as new run
  // =====================================================================================================

  /** Saves the open simulation as the next run of its project, based on it at the current iteration. Outside a project
   *  it creates a project with this simulation as R001. The open file on disk is not changed. */
  void toolSave() throws IOException {
    final CaseInfo r = runOrNull();
    final String p = sessionPath();
    final Path study = r != null ? r.caseDir : null;
    if (!gui) {
      if (study == null) throw new Cancel("not in a project yet: start one with Save as new run in the STAR-CCM+ window");
      saveRun(study, r.label.isEmpty() ? "next" : r.label, "");
      return;
    }
    if (!p.isEmpty() && unsavedChanges() && !confirmUnsaved(Paths.get(p).getFileName().toString())) throw new Cancel(null);
    final int it = currentIteration();
    String sp = Env.pref("studyParent");
    final Path parent0 = sp != null && !sp.isEmpty() && Files.isDirectory(Paths.get(sp)) ? Paths.get(sp)
        : !p.isEmpty() && Paths.get(p).getParent() != null ? Paths.get(p).toAbsolutePath().getParent() : Paths.get(System.getProperty("user.home"));
    Object[] res = Ui.edt(() -> runWindow(r, study, it, parent0));
    if (res == null) throw new Cancel(null);
    if ("newstudy".equals(res[0])) {   // New project from this run: R001 of a new project next to this one
      final Path p1 = study.getParent() == null ? parent0 : study.getParent();
      res = Ui.edt(() -> runWindow(r, null, it, p1));
      if (res == null) throw new Cancel(null);
      startStudy((Path) res[2], (String) res[0], (String) res[1]);
      return;
    }
    if (study == null) startStudy((Path) res[2], (String) res[0], (String) res[1]);
    else saveRun(study, (String) res[0], (String) res[1], r, null, (String) res[2]);
  }

  /** True when the open simulation has unsaved changes (RootObject.isModified). False if n/a. */
  boolean unsavedChanges() {
    try {
      return sim.isModified();
    } catch (Throwable t) {
      log.na("unsaved changes", t);
      return false;
    }
  }

  /** Asks before Save as new run when the open file has unsaved changes. Returns true to continue. */
  boolean confirmUnsaved(String file) {
    String f = Html.esc(file);
    JLabel text = new JLabel("<html><div style='width:380px'><b>" + f + " has unsaved changes.</b><br><br>"
        + "The changes will be saved in the new run only. " + f + " will not be modified and keeps its last saved state.<br><br>"
        + "After saving, the new run is the open simulation.</div></html>");
    text.setFont(text.getFont().deriveFont(Font.PLAIN, 13f));
    javax.swing.Icon warn = javax.swing.UIManager.getIcon("OptionPane.warningIcon");
    JPanel body = new JPanel(new BorderLayout(14, 0));
    if (warn != null) body.add(new JLabel(warn), BorderLayout.WEST);
    body.add(text, BorderLayout.CENTER);
    boolean go = Ui.sheet("Unsaved changes", "", body, Ui.primary("Save as new run"), null);
    log.line("unsaved changes in " + file + (go ? ": saved in the new run only" : ": cancelled"));
    return go;
  }

  /** Save as new run window (Swing thread). Returns {name, comment, group} in a project, {name, description, project
   *  folder} for a new project, {"newstudy"} for New project from this run, or null when cancelled. */
  Object[] runWindow(final CaseInfo r, final Path study, final int it, Path parent0) {
    final boolean first = study == null;
    final JTextField name = Ui.hintField("", first ? "e.g. baseline" : "e.g. finer_mesh", 22);
    name.setFont(name.getFont().deriveFont(Font.BOLD, 15f));
    final JTextField note = Ui.hintField("", first ? "one line" : "optional", 30);
    final JTextField sname = Ui.hintField("", "e.g. ISO_rebuild_2026", 22);
    final JTextField where = new JTextField(parent0.toString(), 24);
    JButton browse = new JButton("...");
    browse.setToolTipText("Choose the folder");
    browse.addActionListener(e -> {
      JFileChooser fc = new JFileChooser(where.getText());
      fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
      fc.setDialogTitle("Folder of the project");
      if (fc.showOpenDialog(where) == JFileChooser.APPROVE_OPTION) where.setText(fc.getSelectedFile().getPath());
    });
    final int n = first ? 1 : nextRun(study);
    final JLabel file = new JLabel(" ");
    file.setFont(file.getFont().deriveFont(Font.BOLD, 13f));
    // group folder of the new run, by default the one of the source run
    final String[] place = {first ? "" : groupOf(study, r.simFile)};
    final JLabel inLbl = Ui.muted(" ");
    final JButton pickDir = new JButton(actionIcon(1));
    pickDir.setToolTipText("Another folder of the project");
    pickDir.setFocusable(false);
    pickDir.setContentAreaFilled(false);
    pickDir.setBorderPainted(false);
    pickDir.setMargin(new java.awt.Insets(0, 2, 0, 2));
    pickDir.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
    final Runnable showPlace = () -> {
      if (first) return;
      inLbl.setText("in  " + study.getFileName() + (place[0].isEmpty() ? "" : "/" + place[0]));
    };
    showPlace.run();
    pickDir.addActionListener(e -> {
      JFileChooser fc = new JFileChooser(place[0].isEmpty() ? study.toFile() : study.resolve(place[0]).toFile());
      fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
      fc.setDialogTitle("Folder for the new run (inside " + study.getFileName() + ")");
      if (fc.showOpenDialog(pickDir) != JFileChooser.APPROVE_OPTION) return;
      Path d = fc.getSelectedFile().toPath().toAbsolutePath().normalize();
      if (!(Fs.same(d, study) || Fs.under(d, study))) {
        JOptionPane.showMessageDialog(pickDir, "Choose a folder inside the project " + study.getFileName() + ".", "SimKit",
            JOptionPane.WARNING_MESSAGE);
        return;
      }
      if (Files.isRegularFile(d.resolve(RUN_TXT))) d = d.getParent();   // a run folder was picked: use its parent
      place[0] = Fs.same(d, study) ? "" : study.relativize(d).toString().replace('\\', '/');
      showPlace.run();
    });
    final Runnable upd = () -> {
      String t = name.getText().trim();
      if (t.isEmpty()) {
        file.setForeground(Ui.MUTED);
        file.setText(runId(n) + "_\u2026.sim");
      } else {
        try {
          file.setText(runId(n) + "_" + runName(t) + ".sim");
          file.setForeground(new java.awt.Color(0x1D, 0x27, 0x33));
        } catch (Cancel x) {
          file.setText("Name: letters, digits, _ and - only");
          file.setForeground(Ui.RED);
        }
      }
      String sep = java.io.File.separator, w = where.getText().trim(), sn = sname.getText().trim();
      String st = first ? (w.isEmpty() ? "?" : w.replaceAll("[\\\\/]+$", "")) + sep + (sn.isEmpty() ? "\u2026" : sn) : study.toString();
      file.setToolTipText(st + sep + "sims");   // plain string, the typed path may not be valid yet
    };
    // family tree with the new run as a dashed card
    final RunTree tree = first ? null : new RunTree();
    JScrollPane treeView = null;
    if (tree != null) {
      final String sn0 = study.getFileName().toString();
      tree.source = () -> studyRows(study);
      tree.shown = x -> x.matches(".*\\.v[0-9]+$") ? runId(runOf(x)) : x;
      tree.openId = sn0 + ".v" + String.format(Locale.ROOT, "%03d", r.nnn);
      tree.ghost = new String[] {sn0 + ".v" + String.format(Locale.ROOT, "%03d", n), "", tree.openId};
      tree.relayout();
      treeView = new JScrollPane(tree);
      treeView.setBorder(BorderFactory.createLineBorder(new java.awt.Color(0xE3, 0xE7, 0xEC)));
      treeView.getViewport().setBackground(java.awt.Color.WHITE);
      java.awt.Dimension pd = tree.getPreferredSize();
      treeView.setPreferredSize(new java.awt.Dimension(Math.min(640, pd.width + 4), Math.min(230, pd.height + 4)));
      treeView.setAlignmentX(0f);
      final JScrollPane tv = treeView;
      javax.swing.SwingUtilities.invokeLater(() -> {
        java.awt.Rectangle gb = tree.ghostBox();
        if (gb != null) tree.scrollRectToVisible(new java.awt.Rectangle(gb.x - 260, gb.y - 40, gb.width + 300, gb.height + 80));
        tv.repaint();
      });
    }
    final Runnable upd2 = () -> {
      upd.run();
      if (tree != null) {
        String t = name.getText().trim().replaceAll("\\s+", "_");
        tree.ghost[1] = t;
        tree.repaint();
      }
    };
    javax.swing.event.DocumentListener dl = new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { upd2.run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { upd2.run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { upd2.run(); }
    };
    for (JTextField k : new JTextField[] {name, sname, where}) k.getDocument().addDocumentListener(dl);
    JPanel form = new JPanel(new java.awt.GridBagLayout());
    java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
    g.insets = new java.awt.Insets(5, 0, 5, 12);
    g.anchor = java.awt.GridBagConstraints.WEST;
    g.fill = java.awt.GridBagConstraints.HORIZONTAL;
    int y = 0;
    if (first) {
      g.gridy = y++; form.add(Ui.muted("Project"), g); form.add(sname, g);
      g.gridy = y++; form.add(Ui.muted("Description"), g); form.add(note, g);
      JPanel wp = new JPanel(new BorderLayout(4, 0));
      wp.add(where, BorderLayout.CENTER);
      wp.add(browse, BorderLayout.EAST);
      g.gridy = y++; form.add(Ui.muted("Folder"), g); form.add(wp, g);
    }
    g.gridy = y++; form.add(Ui.muted(first ? "Run name (R001)" : "Name"), g); form.add(name, g);
    if (!first) { g.gridy = y; form.add(Ui.muted("Comment"), g); form.add(note, g); }
    JPanel body = new JPanel();
    body.setLayout(new javax.swing.BoxLayout(body, javax.swing.BoxLayout.Y_AXIS));
    JPanel formRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    formRow.add(form);
    javax.swing.JSeparator sep = new javax.swing.JSeparator();
    List<javax.swing.JComponent> parts = new ArrayList<>();
    if (treeView != null) parts.add(treeView);
    final boolean[] toNew = {false};
    final JButton okB = Ui.primary(first ? "Create" : "Save");
    final JButton newRoot = first ? null : Ui.link("New project from this run…");
    if (newRoot != null) {
      newRoot.setToolTipText("R001 of a new project, coming from " + r.caseId);
      newRoot.addActionListener(e -> {
        toNew[0] = true;
        okB.doClick();   // closes this window, the New project window follows
      });
    }
    parts.addAll(Arrays.asList(formRow, sep, file));
    if (!first) {   // target folder and the folder button
      JPanel where2 = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
      where2.add(inLbl);
      where2.add(javax.swing.Box.createHorizontalStrut(4));
      where2.add(pickDir);
      parts.add(where2);
    }
    for (javax.swing.JComponent k : parts) {
      k.setAlignmentX(0f);
      body.add(k);
      body.add(javax.swing.Box.createVerticalStrut(k == formRow || k == treeView ? 10 : 6));
    }
    upd.run();
    String title = first ? "New project" : "Save as new run";
    String sub = first ? "" : study.getFileName() + "  \u00B7  from " + r.caseId + (r.label.isEmpty() ? "" : " " + r.label) + "  \u00B7  it " + it;
    boolean go = Ui.sheet(title, sub, body, okB, () -> {
      if (toNew[0]) return null;
      try { runName(name.getText()); } catch (Cancel x) { return x.getMessage(); }
      if (!first) return null;
      String sn = sname.getText().trim();
      if (!sn.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,59}")) return "Project: letters, digits, _ . - (no spaces).";
      if (where.getText().trim().isEmpty()) return "Choose the folder.";
      Path d;
      try { d = Paths.get(where.getText().trim()).toAbsolutePath().normalize().resolve(sn); }
      catch (RuntimeException x) { return "Folder: not a valid path."; }
      if (Fs.under(d, Fs.kit()) || Fs.same(d, Fs.kit())) return "Not inside the kit folder.";
      if (isStudy(d)) return "Project " + sn + " already exists there.";
      return null;
    }, newRoot);
    if (!go) return null;
    if (toNew[0]) return new Object[] {"newstudy"};
    String nm = runName(name.getText());
    if (!first) return new Object[] {nm, Fmt.oneLine(note.getText()), place[0]};
    return new Object[] {nm, Fmt.oneLine(note.getText()),
        Paths.get(where.getText().trim()).toAbsolutePath().normalize().resolve(sname.getText().trim())};
  }

  static javax.swing.JComponent left(javax.swing.JComponent c) {
    c.setAlignmentX(0f);
    if (c instanceof JLabel) ((JLabel) c).setBorder(BorderFactory.createEmptyBorder(0, 26, 2, 0));
    return c;
  }

  static JLabel grey(String s) {
    JLabel l = new JLabel(s);
    l.setForeground(java.awt.Color.GRAY);
    return l;
  }

  /** Saves the open simulation as the next run: <group>/R<nnn>_<name>/R<nnn>_<name>.sim with run.txt, the run
   *  parameters and the run label on the scenes. The open file on disk is not changed. */
  CaseInfo saveRun(Path study, String name, String comment) throws IOException {
    CaseInfo from = runOrNull();
    return saveRun(study, name, comment, from, null, from == null ? "" : groupOf(study, from.simFile));
  }

  CaseInfo saveRun(Path study, String name, String comment, CaseInfo from, Map<String, String> extra, String group) throws IOException {
    int it = currentIteration();
    double time = physicalTime();
    String source = from != null ? from.simFile.toString() : sessionPath();
    Fs.allow(study);
    int n = takeRun(study);
    String id = runId(n);
    String base = id + (name.isEmpty() ? "" : "_" + name);
    Path parent = group == null || group.isEmpty() ? study : study.resolve(group);
    Path f = parent.resolve(base).resolve(base + ".sim");   // its own folder: R008_name/R008_name.sim
    Fs.mkdirs(parent);
    try {
      Files.createDirectory(Fs.guard(f.getParent()));   // fails if the folder exists; an existing folder is never reused
    } catch (FileAlreadyExistsException e) {
      throw new Cancel(f.getParent().getFileName() + " already exists in " + parent + ": nothing saved");
    }
    setParam(P_RUN, n);
    setParam(P_FROM, from == null ? 0 : from.nnn);
    setParam(P_FROM_IT, it);
    groupTracking();
    iterSeparator();
    runLabels("Run " + id + (name.isEmpty() ? "" : "  " + name));
    sim.saveState(Fs.guard(f).toString());
    Map<String, String> r = new LinkedHashMap<>();
    r.put("run", id);
    r.put("name", name);
    r.put("comment", comment);
    boolean other = from != null && !Fs.same(from.caseDir, study);   // a run of another project is written as <project>/R004
    r.put("based_on", from != null ? (other ? from.caseDir.getFileName() + "/" + from.caseId : from.caseId)
        : source.isEmpty() ? "" : Paths.get(source).getFileName().toString());
    r.put("based_on_file", source);
    r.put("from_iteration", String.valueOf(it));
    if (unsteadySolver() != null) r.put("from_time", Fmt.num(time));
    r.put("created", Fmt.iso());
    r.put("created_by", Env.user());
    r.put("file", study.relativize(f).toString().replace('\\', '/'));
    if (extra != null) r.putAll(extra);
    Fs.write(f.getParent().resolve(RUN_TXT), identityText(r));
    Scan.clear(study);
    log.line("saved " + f + "\n" + id + (from == null ? "" : " is based on " + from.caseId + " at iteration " + it)
        + "; the file you came from is unchanged. Ctrl+S keeps saving " + f.getFileName() + ".");
    result("saved " + f.getFileName() + (from == null ? "" : "  (based on " + from.caseId + ", iteration " + it + ")"));
    return runOrNull();
  }

  /** Creates a project folder with simkit_project.txt, then saves the open simulation as R001. */
  void startStudy(Path dir, String name, String desc) throws IOException {
    Fs.allow(dir);
    Fs.mkdirs(dir);
    Map<String, String> m = new LinkedHashMap<>();
    m.put("project", dir.getFileName().toString());
    m.put("description", desc);
    m.put("created", Fmt.iso());
    m.put("created_by", Env.user());
    Fs.write(dir.resolve(STUDY_FILE), identityText(m));
    Env.setPref("studyParent", dir.getParent() == null ? "" : dir.getParent().toString());
    log.line("project " + dir);
    saveRun(dir, name, "", runOrNull(), null, "");
  }

  /** Sets the auto-save separator to "_iter_" instead of "@", e.g. R007_base_iter_05000.sim. */
  void iterSeparator() {
    try {
      star.common.AutoSave a = sim.getSimulationIterator().getAutoSave();
      if (!ITER_SEP.equals(a.getSeparator())) a.setSeparator(ITER_SEP);
    } catch (Throwable t) {
      log.na("auto-save name separator", t);
    }
  }

  /** Adds the label "Run R007  baseline" to every scene, so that exported images name their run, and the iteration
   *  or physical time annotation. Scenes created later get it at the next Save as new run or Export. */
  void runLabels(String text) {
    try {
      star.vis.AnnotationManager am = sim.getAnnotationManager();
      star.vis.SimpleAnnotation lab = null;
      Object it = null;
      for (Object a : am.getObjects()) {
        if (a instanceof star.vis.SimpleAnnotation && nm(a).equals("simkit_run")) lab = (star.vis.SimpleAnnotation) a;
        if (it == null && (a instanceof star.vis.PhysicalTimeAnnotation && unsteadySolver() != null
            || a instanceof star.vis.IterationAnnotation && unsteadySolver() == null)) it = a;
      }
      if (lab == null) {
        lab = am.createSimpleAnnotation();
        lab.setPresentationName("simkit_run");
      }
      lab.setText(text);
      int n = 0;
      for (Object sc : sim.getSceneManager().getObjects()) {
        try {
          Object pm = Reflect.invoke(sc, "getAnnotationPropManager");
          if (!(Boolean) Reflect.invoke(pm, "hasPropForAnnotation", lab)) {
            Object prop = Reflect.invoke(pm, "createPropForAnnotation", lab);
            try { Reflect.invoke(prop, "setPosition", new star.base.neo.DoubleVector(new double[] {0.02, 0.95, 0.0})); }
            catch (Throwable t) { /* default position */ }
          }
          if (it != null && !(Boolean) Reflect.invoke(pm, "hasPropForAnnotation", it)) Reflect.invoke(pm, "createPropForAnnotation", it);
          n++;
        } catch (Throwable t) {
          log.na("run label on " + nm(sc), t);
        }
      }
      log.line("  run label \"" + text + "\" on " + n + " scene(s)");
    } catch (Throwable t) {
      log.na("run labels", t);
    }
  }

  // =====================================================================================================
  // Run on cluster (Linux only)
  // =====================================================================================================

  /** Cluster settings: defaults, overridden by config/cluster.csv (columns key, value). */
  Map<String, String> clusterConfig() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("command", "bsub.starccmp --input={file} --cpus={ncpus} --queue={queue} --version={version} --fairshare_group={fairshare} --project={project}");
    m.put("queue_serial", "mc_all_ser");
    m.put("queue_parallel", "mc_all_par");
    m.put("version", "");                 // empty: release of the running STAR-CCM+, e.g. 2606
    m.put("fairshare", "ug_st_std");
    m.put("project", "OTHER_ESA");
    m.put("mem", "1000");                 // [MB] per slot, launcher default
    m.put("estimated_runtime", "360");    // [min], launcher default
    m.put("terminal", "konsole");
    m.put("cells_per_cpu", "50000");      // suggested CPUs = (fluid + solid_cell_weight x solid cells) / cells_per_cpu
    m.put("solid_cell_weight", "0.3");
    m.put("cells_per_cpu_min", "20000");  // warning below this
    m.put("cpu_step", "8");               // suggestions of 16 or more are a multiple of this
    m.put("cpus_max", "");                // largest CPU count per job, empty for no limit
    for (String[] r : config("cluster.csv", new String[] {"key", "value"}, null)) {
      if (r[0] != null && !r[0].trim().isEmpty() && r[1] != null) m.put(r[0].trim(), r[1].trim());
    }
    return m;
  }

  /** {command, queue} for a file and CPU count. One CPU uses the serial queue. */
  String[] submitCommand(Path simFile, int ncpus) {
    return submitCommand(simFile, ncpus, new HashMap<>());
  }

  /** As above with the launcher options mem [MB per slot], jobname, result_dir, estimated_runtime [min] and
   *  send_completed_notification ("1"). Options equal to the launcher default are left out. Placeholders in the
   *  command are {sim} full path, {file} file name (the command runs in the file's folder), {ncpus}, {queue},
   *  {version}, {fairshare} and {project}. */
  String[] submitCommand(Path simFile, int ncpus, Map<String, String> opt) {
    Map<String, String> m = clusterConfig();
    return submitCommand(m, m.getOrDefault("version", "").isEmpty() ? starRelease() : m.get("version"), simFile, ncpus, opt);
  }

  /** Builds the command from the settings and the release, without file access or STAR-CCM+ calls. */
  static String[] submitCommand(Map<String, String> m, String ver, Path simFile, int ncpus, Map<String, String> opt) {
    String q = ncpus <= 1 ? m.get("queue_serial") : m.get("queue_parallel");
    String path = simFile.toString().replace('\\', '/');
    if (path.contains(" ")) path = "'" + path + "'";
    String file = simFile.getFileName().toString();
    if (file.contains(" ")) file = "'" + file + "'";
    String cmd = m.getOrDefault("command", "").replace("{sim}", path).replace("{file}", file).replace("{ncpus}", String.valueOf(ncpus))
        .replace("{queue}", q == null ? "" : q).replace("{version}", ver == null ? "" : ver).replace("{fairshare}", m.getOrDefault("fairshare", ""))
        .replace("{project}", m.getOrDefault("project", ""));
    StringBuilder more = new StringBuilder();
    for (String k : new String[] {"mem", "estimated_runtime"}) {
      String v = opt.getOrDefault(k, "").trim();
      if (!v.isEmpty() && !v.equals(m.getOrDefault(k, ""))) more.append(" --").append(k).append('=').append(v);
    }
    for (String k : new String[] {"jobname", "result_dir"}) {
      String v = opt.getOrDefault(k, "").trim();
      if (!v.isEmpty()) more.append(" --").append(k).append('=').append(v.matches("[A-Za-z0-9_./+-]+") ? v : "'" + v.replace("'", "") + "'");
    }
    if ("1".equals(opt.get("send_completed_notification"))) more.append(" --send_completed_notification");
    return new String[] {cmd + more, q};
  }

  /** Release of the running STAR-CCM+ in the cluster's form, e.g. 21.04.009 -> 2606 and 18.06 -> 2310. The year is
   *  major + 5, and minor 02, 04, 06 maps to month 02, 06, 10. "" if not readable. */
  String starRelease() {
    try {
      String r = String.valueOf(Reflect.invoke(Reflect.invoke(sim, "getStarVersion"), "getString", "ReleaseNumber"));
      Matcher mm = Pattern.compile("^([0-9]+)\\.([0-9]+)").matcher(r);
      if (!mm.find()) return "";
      int major = Integer.parseInt(mm.group(1)), minor = Integer.parseInt(mm.group(2));
      String mon = minor == 2 ? "02" : minor == 4 ? "06" : minor == 6 ? "10" : String.format("%02d", minor);
      return (major + 5) + mon;
    } catch (Throwable t) {
      return "";
    }
  }

  /** Wraps a component in a left-aligned row so that it keeps its preferred size. */
  static JPanel wrapLeft(java.awt.Component c) {
    JPanel p = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    p.add(c);
    return p;
  }

  /** Writes a submit script to submit/ of the run folder, or to .simkit/ next to a file outside a run folder. The
   *  script changes to the file's folder, runs the command and tees its output to a .log for the job number. */
  Path writeSubmitScript(Path simFile, String cmd) throws IOException {
    Path dir = simFile.getParent();
    String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
    String base = simFile.getFileName().toString().replaceFirst("\\.sim$", "");
    Path rd = runDirOf(simFile);
    Path sd = rd != null ? rd.resolve("submit") : dir.resolve(".simkit");
    Path script = sd.resolve("submit_" + base + "_" + stamp + ".sh");
    Path out = sd.resolve("submit_" + base + "_" + stamp + ".log");
    Fs.allow(dir);
    Fs.write(script, "#!/bin/bash\n# SimKit: " + base + " submitted by " + Env.user() + " on " + Fmt.iso() + "\ncd '"
        + dir.toString().replace('\\', '/') + "' || exit 1\necho \"$ " + cmd.replace("\"", "\\\"") + "\"\n" + cmd + " 2>&1 | tee '"
        + out.toString().replace('\\', '/') + "'\n");
    return script;
  }

  /** Result of the Run on cluster window. */
  static final class SubmitChoice {
    int cpus;
    final Map<String, String> opt = new HashMap<>();   // mem, estimated_runtime, jobname, result_dir, send_completed_notification
    boolean moreOpen;
    String command = "", queue = "";
  }

  /** Run on cluster (Linux only). Saves the file in place with _iter_ naming, runs the submit command in a terminal
   *  opened in the file's folder, then reads the job number from the launcher output. */
  void toolSubmit() throws IOException {
    if (Fs.WINDOWS) throw new Cancel("Run on cluster works on the Linux machines only (bsub is not reachable from Windows). Nothing done.");
    final CaseInfo c = requireCase();
    final Path f = Paths.get(sessionPath()).toAbsolutePath().normalize();
    final List<String[]> checks = preSubmitChecks();   // STAR-CCM+ calls, so read here and not on the Swing thread
    checks.sort((p, q) -> Boolean.compare("ok".equals(p[0]), "ok".equals(q[0])));   // warnings first
    for (String[] k : checks) log.line("  pre-submit " + k[0] + "  " + k[1] + (k.length > 2 ? " (" + k[2] + ")" : ""));
    final Map<String, String> cfg = clusterConfig();
    final String release = cfg.getOrDefault("version", "").isEmpty() ? starRelease() : cfg.get("version");
    final Map<String, String> prefs = new HashMap<>();
    for (String k : new String[] {"ncpus", "clusterMem", "clusterRuntime", "clusterMail", "clusterMore"}) {
      String v = Env.pref(k);
      if (v != null) prefs.put(k, v);
    }
    final String last = lastSubmission(c, f);
    String[] lastRow = lastSubmissionRow(c, f);
    final int lastCpus = lastRow != null && lastRow[4].trim().matches("[0-9]{1,5}") ? Integer.parseInt(lastRow[4].trim()) : 0;
    final double[] cells = cellSplit();
    if (cells != null) log.line("  cells: " + Fmt.num(cells[0]) + " fluid, " + Fmt.num(cells[1]) + " solid");
    SubmitChoice r = Ui.edt(() -> submitWindow(f, c.caseId, checks, cfg, release, prefs, last, cells, lastCpus));
    if (r == null) throw new Cancel(null);
    Env.setPref("ncpus", String.valueOf(r.cpus));
    Env.setPref("clusterMem", r.opt.getOrDefault("mem", ""));
    Env.setPref("clusterRuntime", r.opt.getOrDefault("estimated_runtime", ""));
    Env.setPref("clusterMail", r.opt.getOrDefault("send_completed_notification", ""));
    Env.setPref("clusterMore", r.moreOpen ? "1" : "");
    iterSeparator();
    sim.saveState(Fs.guard(f).toString());
    String[] sc = submitCommand(cfg, release, f, r.cpus, r.opt);
    Path script = writeSubmitScript(f, sc[0]);
    Path logFile = script.resolveSibling(script.getFileName().toString().replaceFirst("\\.sh$", ".log"));
    Path subs = script.getParent().resolve("submissions.csv");
    boolean fresh = !Files.isRegularFile(subs);
    try (java.io.Writer w = Files.newBufferedWriter(Fs.guard(subs), StandardCharsets.UTF_8,
        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
      if (fresh) w.write(Csv.row(new String[] {"submitted", "by", "run", "file", "ncpus", "queue", "command", "script"}));
      w.write(Csv.row(new String[] {Fmt.iso(), Env.user(), c.caseId, f.toString(), String.valueOf(r.cpus), sc[1], sc[0],
          script.toString()}));
    } catch (Throwable t) {
      log.na("submission record", t);
    }
    String term = cfg.getOrDefault("terminal", "konsole");
    // The terminal closes when the launcher confirms the job, and stays open otherwise so the error can be read.
    String inner = "bash '" + script + "'; echo; "
        + "if grep -qE 'Job <[0-9]+> is submitted to queue' '" + logFile + "'; then "
        + "echo 'SimKit: confirmed, closing window...'; sleep 2; "
        + "else echo 'SimKit: submission not confirmed, keeping window open.'; exec bash; fi";
    List<String[]> tries = new ArrayList<>();
    tries.add(term.equals("konsole") ? new String[] {"konsole", "--workdir", f.getParent().toString(), "-e", "bash", "-c", inner}
        : new String[] {term, "-e", "bash", "-c", inner});
    tries.add(new String[] {"konsole", "--workdir", f.getParent().toString(), "-e", "bash", "-c", inner});
    tries.add(new String[] {"gnome-terminal", "--working-directory=" + f.getParent(), "--", "bash", "-c", inner});
    tries.add(new String[] {"xterm", "-e", "bash", "-c", inner});
    for (String[] t : tries) {
      try {
        new ProcessBuilder(t).directory(f.getParent().toFile()).start();
        log.line("command: " + sc[0]);
        result("Submitted on " + plural(r.cpus, "CPU", "CPUs") + " to " + sc[1] + " (" + t[0] + "). Log: submit/" + logFile.getFileName());
        watchJob(logFile, c);
        return;
      } catch (IOException e) { /* try the next terminal */ }
    }
    copyText(sc[0]);
    result("No terminal found (konsole, gnome-terminal, xterm). Command copied: paste it in a terminal opened in " + f.getParent());
  }

  /** The run's last row of submissions.csv, or null. */
  String[] lastSubmissionRow(CaseInfo c, Path f) {
    try {
      Path rd = runDirOf(f);
      Path subs = (rd != null ? rd.resolve("submit") : f.getParent().resolve(".simkit")).resolve("submissions.csv");
      if (!Files.isRegularFile(subs)) return null;
      List<String[]> rows = Csv.parse(Fs.read(subs));
      String[] last = null;
      for (int i = 1; i < rows.size(); i++) if (rows.get(i).length > 5 && c.caseId.equals(rows.get(i)[2])) last = rows.get(i);
      return last;
    } catch (Throwable t) {
      return null;
    }
  }

  /** "Last submitted <date> on <n> CPUs to <queue> (job <n>)." from submissions.csv and run.txt, or null. */
  String lastSubmission(CaseInfo c, Path f) {
    try {
      String[] last = lastSubmissionRow(c, f);
      if (last == null) return null;
      String job = "";
      try { String j = readIdentity(runRecord(c.caseDir, c.nnn)).get("last_job"); if (j != null && !j.isEmpty()) job = " (job " + j + ")"; }
      catch (Throwable t) { /* no record */ }
      String when = last[0].length() >= 16 ? last[0].substring(0, 16).replace('T', ' ') : last[0];
      return "Last submitted " + when + " on " + last[4] + " CPUs to " + last[5] + job + ".";
    } catch (Throwable t) {
      return null;
    }
  }

  /** Polls the launcher log for up to 90 s. "Job <n> is submitted to queue <q>" goes to the status line and to
   *  last_job in run.txt; a rejection shows in red on the status line. */
  void watchJob(final Path logFile, final CaseInfo c) {
    final java.util.regex.Pattern ok = java.util.regex.Pattern.compile("Job <([0-9]+)> is submitted to queue <([^>]+)>");
    Thread w = new Thread(() -> {
      for (int i = 0; i < 90; i++) {
        try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        String text;
        try { if (!Files.isRegularFile(logFile)) continue; text = new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8); }
        catch (Throwable t) { continue; }
        Matcher m = ok.matcher(text);
        if (m.find()) {
          postStatus("Job " + m.group(1) + " submitted to " + m.group(2) + " (" + c.caseId + ").", 0);
          try {
            Path rec = runRecord(c.caseDir, c.nnn);
            Map<String, String> id = readIdentity(rec);
            id.put("last_job", m.group(1));
            Fs.write(rec, identityText(id));
          } catch (Throwable t) { /* the job number is still on the status line */ }
          return;
        }
        if (text.contains("Job not submitted") || text.contains("Request aborted") || text.contains("command not found")) {
          postStatus("Not submitted: see the terminal and submit/" + logFile.getFileName() + ".", 2);
          return;
        }
      }
    }, "SimKit job number");
    w.setDaemon(true);
    w.start();
  }

  /** Sets the status line from a background thread. level is 0 done, 1 amber, 2 red. */
  void postStatus(String text, int level) {
    lastStatus = text;
    lastLevel = level;
    javax.swing.SwingUtilities.invokeLater(this::showStatus);
  }

  /** Run on cluster window (Swing thread). It makes no STAR-CCM+ call, so it can be shown offline. checks are
   *  {state, text[, detail]} with warnings first. prefs holds ncpus, clusterMem, clusterRuntime, clusterMail and
   *  clusterMore. last is the last submission line or null, cells is {fluid, solid} or null without mesh, lastCpus is
   *  0 for a run never submitted. Returns null when cancelled. */
  static SubmitChoice submitWindow(final Path file, String runId, final List<String[]> checks, final Map<String, String> cfg,
      final String release, Map<String, String> prefs, String last, final double[] cells, int lastCpus) {
    java.util.function.Function<String, JLabel> head = s -> {
      JLabel l = new JLabel(s);
      l.setFont(l.getFont().deriveFont(Font.BOLD));
      return l;
    };
    final int[] sug = suggestCpus(cfg, cells);   // CPUs: last submission, else suggestion, else last value used
    final double eff = effectiveCells(cfg, cells);
    final double cpcMin = cfgNum(cfg, "cells_per_cpu_min", 20000);
    final int cpuMax = (int) cfgNum(cfg, "cpus_max", 0);
    final String pc = lastCpus > 0 ? String.valueOf(lastCpus) : sug != null ? String.valueOf(sug[0]) : prefs.getOrDefault("ncpus", "1");
    final JTextField n = new JTextField(pc.matches("[0-9]{1,5}") ? pc : "1", 6);
    final JLabel state = Ui.muted(" ");
    final JButton sugLink = Ui.link(sug == null ? "" : "Suggested: " + sug[0] + (sug[1] == 1 ? " (team limit)" : ""));
    sugLink.setMnemonic('S');
    sugLink.setVisible(sug != null);
    if (sug != null) {
      sugLink.setToolTipText(cellsShort(cells[0] + cells[1]) + " cells" + (cells[1] > 0 ? " (" + cellsShort(cells[0]) + " fluid, "
          + cellsShort(cells[1]) + " solid × " + shortNum(cfgNum(cfg, "solid_cell_weight", 0.3)) + ")" : "") + "  ·  "
          + grouped(cfgNum(cfg, "cells_per_cpu", 50000)) + " cells per CPU. Set in config/cluster.csv.");
      sugLink.addActionListener(e -> {
        n.setText(String.valueOf(sug[0]));
        n.requestFocusInWindow();
        n.selectAll();
      });
    }
    final String dMem = cfg.getOrDefault("mem", "1000"), dRt = cfg.getOrDefault("estimated_runtime", "360");
    final String pMem = prefs.getOrDefault("clusterMem", ""), pRt = prefs.getOrDefault("clusterRuntime", "");
    final JTextField mem = new JTextField(pMem.matches("[0-9]+") ? pMem : dMem, 6);
    final JTextField rt = new JTextField(pRt.matches("[0-9]+") ? pRt : dRt, 6);
    // job name: the .sim name, with characters the launcher refuses replaced by '_'
    final String simJob = file.getFileName().toString().replaceFirst("(?i)\\.sim$", "").replaceAll("[^A-Za-z0-9_.-]+", "_");
    final JTextField jobname = Ui.hintField(simJob, "STARCCMP_<file>", 22);
    final JTextField resdir = Ui.hintField("", "The run folder", 22);
    final javax.swing.JCheckBox mail = new javax.swing.JCheckBox("Send an email when the job is completed", "1".equals(prefs.get("clusterMail")));
    mail.setFont(mail.getFont().deriveFont(Font.PLAIN));
    mail.setToolTipText("--send_completed_notification");
    mem.setToolTipText("--mem, MB per slot (per CPU).");
    rt.setToolTipText("--estimated_runtime, minutes.");
    jobname.setToolTipText("--jobname. Letters, digits, _ . - only. Empty: the launcher default STARCCMP_<file>.");
    resdir.setToolTipText("--result_dir. Folder the results are copied to at the end of the job.");
    for (JTextField t : new JTextField[] {n, mem, rt, jobname, resdir}) t.putClientProperty("simkit.esc.close", Boolean.TRUE);
    final JLabel optErr = new JLabel(" "), folderNote = new JLabel(" "), summary = Ui.muted(" ");
    optErr.setForeground(Ui.RED);
    folderNote.setForeground(Ui.AMBER);
    final javax.swing.JTextArea area = new javax.swing.JTextArea(3, 70);
    area.setEditable(false);
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
    area.setBackground(Ui.BAND);
    area.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
    final JButton copy = Ui.link("Copy"), go = Ui.primary("Save and submit");
    copy.setMnemonic('O');
    go.setToolTipText("Saves " + file.getFileName() + ", then runs the command in a terminal.");
    final SubmitChoice choice = new SubmitChoice();
    final String[] lastCmd = {""};
    final Map<String, String> opt = new HashMap<>();
    final java.util.function.Supplier<String> teamProblem = () -> {
      if (cfg.getOrDefault("command", "").trim().isEmpty()) return "No command in config/cluster.csv.";
      if (cfg.getOrDefault("command", "").contains("{project}") && cfg.getOrDefault("project", "").trim().isEmpty())
        return "No project in config/cluster.csv: the launcher rejects the job.";
      if (cfg.getOrDefault("command", "").contains("{version}") && release.isEmpty())
        return "STAR-CCM+ release not read. Set version in config/cluster.csv (e.g. 2310).";
      return null;
    };
    final java.util.function.Supplier<String> cpuProblem = () -> {
      String t = n.getText().trim();
      return t.matches("[0-9]{1,5}") && Integer.parseInt(t) >= 1 ? null : "Enter a whole number, 1 or more.";
    };
    final java.util.function.Supplier<String> optProblem = () -> {
      if (!mem.getText().trim().matches("[0-9]{1,7}") || Integer.parseInt(mem.getText().trim()) < 1) return "Memory per slot: a whole number of MB, 1 or more.";
      if (!rt.getText().trim().matches("[0-9]{1,5}") || Integer.parseInt(rt.getText().trim()) < 1) return "Estimated run time: a whole number of minutes, 1 or more.";
      if (!jobname.getText().trim().isEmpty() && !jobname.getText().trim().matches("[A-Za-z0-9_.-]+")) return "Job name: letters, digits, _ . - only.";
      if (!resdir.getText().trim().isEmpty() && !resdir.getText().trim().startsWith("/")) return "Copy results to: an absolute path (starts with /).";
      return null;
    };
    final java.util.function.Supplier<String> problem = () -> {
      String p = teamProblem.get();
      if (p == null) p = cpuProblem.get();
      if (p == null) p = optProblem.get();
      return p;
    };

    // More options
    JPanel grid = new JPanel(new java.awt.GridBagLayout());
    java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
    g.anchor = java.awt.GridBagConstraints.WEST;
    g.insets = new java.awt.Insets(2, 0, 2, 10);
    Object[][] formRows = {{"Memory per slot", mem, "MB   Launcher default: " + dMem}, {"Estimated run time", rt, "min   Launcher default: " + dRt},
        {"Job name", jobname, ""}, {"Copy results to", resdir, ""}};
    for (int i = 0; i < formRows.length; i++) {
      g.gridy = i;
      g.gridx = 0;
      grid.add(new JLabel((String) formRows[i][0]), g);
      g.gridx = 1;
      JPanel cellp = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));   // unit next to the field
      cellp.add((java.awt.Component) formRows[i][1]);
      if (!((String) formRows[i][2]).isEmpty()) cellp.add(Ui.muted((String) formRows[i][2]));
      grid.add(cellp, g);
    }
    g.gridx = 2;   // filler takes the spare width so the grid stays left-aligned
    g.gridy = 0;
    g.weightx = 1;
    grid.add(javax.swing.Box.createHorizontalGlue(), g);
    final JPanel morePane = new JPanel();
    morePane.setLayout(new javax.swing.BoxLayout(morePane, javax.swing.BoxLayout.Y_AXIS));
    for (javax.swing.JComponent k : new javax.swing.JComponent[] {grid, folderNote, mail, optErr,
        Ui.muted("Options left at the launcher default are not added to the command.")}) {
      k.setAlignmentX(0f);
      morePane.add(k);
    }
    morePane.setBorder(BorderFactory.createEmptyBorder(4, 16, 0, 0));
    final JButton moreLink = Ui.link("More options ▸");
    moreLink.setMnemonic('M');
    morePane.setVisible("1".equals(prefs.get("clusterMore")));

    final Runnable upd = () -> {
      opt.put("mem", mem.getText().trim());
      opt.put("estimated_runtime", rt.getText().trim());
      opt.put("jobname", jobname.getText().trim());
      opt.put("result_dir", resdir.getText().trim());
      opt.put("send_completed_notification", mail.isSelected() ? "1" : "");
      String cp = cpuProblem.get(), op = optProblem.get(), tp = teamProblem.get();
      if (cp != null) {
        state.setForeground(Ui.RED);
        state.setText(cp);
      } else {
        int k = Integer.parseInt(n.getText().trim());
        String[] sc = submitCommand(cfg, release, file, k, opt);
        String note = "";
        if (cpuMax > 0 && k > cpuMax) note = "  ·  above the team limit of " + cpuMax;
        else if (k >= 2 && !Double.isNaN(eff) && eff / k < cpcMin)
          note = "  ·  " + grouped(Math.round(eff / k / 100.0) * 100) + " cells per CPU, poor scaling below " + grouped(cpcMin);
        state.setForeground(note.isEmpty() ? Ui.MUTED : Ui.AMBER);
        state.setText((k == 1 ? "Serial" : "Parallel") + "  ·  queue " + sc[1] + note);
        if (op == null) { lastCmd[0] = sc[0]; choice.queue = sc[1]; }
      }
      area.setText(lastCmd[0]);
      area.setForeground(cp == null && op == null ? java.awt.Color.BLACK : Ui.FAINT);
      optErr.setText(op == null ? " " : op);
      if (op != null && !morePane.isVisible()) moreLink.doClick();
      String rd = resdir.getText().trim();
      folderNote.setText(!rd.isEmpty() && rd.startsWith("/") && !Files.isDirectory(Paths.get(rd)) ? "Folder not found from this machine." : " ");
      List<String> s = new ArrayList<>();
      if (!mem.getText().trim().equals(dMem)) s.add("memory " + mem.getText().trim() + " MB");
      if (!rt.getText().trim().equals(dRt)) s.add("run time " + rt.getText().trim() + " min");
      if (!jobname.getText().trim().isEmpty() && !jobname.getText().trim().equals(simJob)) s.add("job name " + jobname.getText().trim());
      if (!resdir.getText().trim().isEmpty()) s.add("results to " + resdir.getText().trim());
      if (mail.isSelected()) s.add("email");
      summary.setText(morePane.isVisible() || s.isEmpty() ? " " : Ui.cap(String.join("  ·  ", s)));
      if (sug != null) sugLink.setEnabled(!String.valueOf(sug[0]).equals(n.getText().trim()));
      boolean okNow = cp == null && op == null && tp == null;
      copy.setEnabled(okNow);
      go.setEnabled(okNow);
    };
    moreLink.addActionListener(e -> {
      morePane.setVisible(!morePane.isVisible());
      moreLink.setText(morePane.isVisible() ? "More options ▾" : "More options ▸");
      upd.run();
      java.awt.Window w = javax.swing.SwingUtilities.getWindowAncestor(moreLink);
      if (w != null) w.pack();
    });
    if (morePane.isVisible()) moreLink.setText("More options ▾");
    for (JTextField t : new JTextField[] {n, mem, rt, jobname, resdir}) {
      t.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
        @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { upd.run(); }
        @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { upd.run(); }
        @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { upd.run(); }
      });
    }
    mail.addActionListener(e -> upd.run());
    n.addFocusListener(new java.awt.event.FocusAdapter() {
      @Override public void focusGained(java.awt.event.FocusEvent e) { javax.swing.SwingUtilities.invokeLater(n::selectAll); }
    });
    for (final int d : new int[] {1, -1}) {   // Up and Down keys change the CPU count by 1
      String key = d > 0 ? "UP" : "DOWN";
      n.getInputMap().put(javax.swing.KeyStroke.getKeyStroke(key), "simkit." + key);
      n.getActionMap().put("simkit." + key, new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) {
          String t = n.getText().trim();
          int k = t.matches("[0-9]{1,5}") ? Integer.parseInt(t) : 1;
          n.setText(String.valueOf(Math.max(1, k + d)));
        }
      });
    }
    final String copyText = "Copy", copiedText = "Copied";
    copy.setPreferredSize(new java.awt.Dimension(Math.max(copy.getFontMetrics(copy.getFont()).stringWidth(copiedText),
        copy.getFontMetrics(copy.getFont()).stringWidth(copyText)) + 12, copy.getPreferredSize().height));
    copy.addActionListener(e -> {
      if (lastCmd[0].isEmpty()) return;
      copyText(lastCmd[0]);
      copy.setText(copiedText);
      javax.swing.Timer t = new javax.swing.Timer(1500, x -> copy.setText(copyText));
      t.setRepeats(false);
      t.start();
    });

    // Checks
    int warn = 0;
    for (String[] k : checks) if (!"ok".equals(k[0])) warn++;
    final javax.swing.table.AbstractTableModel cm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return checks.size(); }
      @Override public int getColumnCount() { return 2; }
      @Override public Object getValueAt(int r, int c) { return c == 0 ? checks.get(r)[0] : checks.get(r)[1]; }
    };
    final JTable ct = plainTable(cm);
    ct.setTableHeader(null);
    ct.setFocusable(false);
    ct.setRowSelectionAllowed(false);
    ct.putClientProperty("simkit.empty", "No check available.");
    final Ui.PillCell pill = new Ui.PillCell();
    pill.setFont(ct.getFont());
    pill.setBackground(java.awt.Color.WHITE);
    final JLabel done = Ui.doneCell();
    done.setBackground(java.awt.Color.WHITE);
    ct.getColumnModel().getColumn(0).setCellRenderer((tb, v, sel, foc, r, c) -> {
      String st = checks.get(r)[0];
      if ("ok".equals(st)) return done;
      return pill.set("na".equals(st) ? "Not read" : "Warning", Ui.PILL_AMBER, null, null);
    });
    ct.getColumnModel().getColumn(1).setCellRenderer(new javax.swing.table.DefaultTableCellRenderer() {
      private static final long serialVersionUID = 1L;
      @Override public java.awt.Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean f, int r, int c) {
        super.getTableCellRendererComponent(tb, v, false, false, r, c);
        String[] k = checks.get(r);
        setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
        setBackground(java.awt.Color.WHITE);
        setForeground("ok".equals(k[0]) ? Ui.MUTED : java.awt.Color.BLACK);
        setToolTipText(k.length > 2 && k[2] != null && !k[2].isEmpty() ? "<html>" + Html.esc(k[1]) + "<br>" + Html.esc(k[2]) + "</html>" : k[1]);
        return this;
      }
    });
    ct.getColumnModel().getColumn(0).setMinWidth(90);
    ct.getColumnModel().getColumn(0).setMaxWidth(90);

    JPanel cpuRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0));
    JLabel cl = new JLabel("CPUs");
    cl.setDisplayedMnemonic('C');
    cl.setLabelFor(n);
    n.setToolTipText("1 = serial queue (" + cfg.getOrDefault("queue_serial", "") + "). 2 or more = parallel queue ("
        + cfg.getOrDefault("queue_parallel", "") + ").");
    cpuRow.add(cl);
    cpuRow.add(n);
    cpuRow.add(sugLink);
    cpuRow.add(state);
    JPanel moreRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0));
    moreRow.add(moreLink);
    moreRow.add(summary);
    JPanel cmdHead = new JPanel(new BorderLayout());
    cmdHead.add(head.apply("Command"), BorderLayout.WEST);
    cmdHead.add(copy, BorderLayout.EAST);
    JScrollPane cmdScroll = plainScroll(area, 620, area.getPreferredSize().height + 4);
    cmdScroll.getViewport().setBackground(Ui.BAND);
    cmdScroll.setHorizontalScrollBarPolicy(javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    String tp = teamProblem.get();
    JLabel team = new JLabel(tp != null ? tp : "Team settings: project " + cfg.getOrDefault("project", "") + "  ·  fairshare group "
        + cfg.getOrDefault("fairshare", "") + "  ·  STAR-CCM+ " + release);
    team.setForeground(tp != null ? Ui.RED : Ui.MUTED);
    team.setToolTipText("From config/cluster.csv. Release: " + (cfg.getOrDefault("version", "").isEmpty() ? "from the STAR-CCM+ that runs SimKit."
        : "fixed in cluster.csv."));
    JPanel chkHead = new JPanel(new BorderLayout());
    chkHead.add(head.apply("Pre-submit check"), BorderLayout.WEST);
    JLabel counts = new JLabel(warn > 0 ? plural(warn, "warning", "warnings") + "  ·  " + (checks.size() - warn) + " ok" : checks.size() + " ok");
    counts.setForeground(warn > 0 ? Ui.AMBER : Ui.GREEN);
    chkHead.add(counts, BorderLayout.EAST);
    JScrollPane chkScroll = plainScroll(ct, 620, Math.max(1, Math.min(5, checks.size())) * ct.getRowHeight() + 4);
    String base = file.getFileName().toString().replaceFirst("\\.sim$", "").replaceFirst(java.util.regex.Pattern.quote(ITER_SEP) + "[0-9]+$", "");
    List<javax.swing.JComponent> parts = new ArrayList<>();
    JLabel hJob = head.apply("Job");
    parts.add(hJob);
    parts.add(cpuRow);
    if (last != null) parts.add(Ui.muted(last));
    parts.add(moreRow);
    parts.add(morePane);
    parts.add(cmdHead);
    parts.add(cmdScroll);
    parts.add(team);
    parts.add(chkHead);
    parts.add(chkScroll);
    if (warn > 0) parts.add(Ui.muted("Warnings do not block the submission."));
    JLabel foot = Ui.muted("<html>The file is saved, then the command runs in a terminal opened in the run folder.<br>Files written by the job "
        + "return as " + Html.esc(base + ITER_SEP) + "&lt;n&gt;.sim.</html>");
    parts.add(foot);
    JPanel body = new JPanel();
    body.setLayout(new javax.swing.BoxLayout(body, javax.swing.BoxLayout.Y_AXIS));
    for (javax.swing.JComponent k : parts) {
      k.setAlignmentX(0f);
      if (k == cmdHead || k == chkHead || k == foot) body.add(javax.swing.Box.createVerticalStrut(14));
      body.add(k);
      body.add(javax.swing.Box.createVerticalStrut(k == hJob || k == cmdHead || k == chkHead ? 4 : 6));
    }
    upd.run();
    javax.swing.SwingUtilities.invokeLater(n::requestFocusInWindow);
    String folder = String.valueOf(file.getParent());
    String sub = runId + "  ·  " + file.getFileName() + "  ·  " + (folder.length() > 50 ? "…" + folder.substring(folder.length() - 49) : folder);
    boolean ok = Ui.sheet("Run on cluster", sub, body, go, () -> {
      upd.run();
      String p = problem.get();
      if (p != null) return p;
      choice.cpus = Integer.parseInt(n.getText().trim());
      choice.opt.putAll(opt);
      choice.moreOpen = morePane.isVisible();
      choice.command = lastCmd[0];
      return null;
    });
    return ok ? choice : null;
  }

  static void copyText(String t) {
    try {
      java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(t), null);
    } catch (Throwable x) { /* no clipboard (batch) */ }
  }

  /** Pre-submit checks as {state, text[, detail]}. state is "ok", "!" (warning) or "na" (not readable). detail
   *  lists names and is shown as a tooltip. */
  List<String[]> preSubmitChecks() {
    List<String[]> out = new ArrayList<>();
    try {
      boolean mesh = false;
      for (Object rep : sim.getRepresentationManager().getObjects()) if (rep instanceof FvRepresentation) mesh = true;
      out.add(new String[] {mesh ? "ok" : "!", mesh ? "Volume mesh present" : "No volume mesh: the job meshes first, or fails"});
    } catch (Throwable t) { out.add(new String[] {"na", "Volume mesh", reason(t)}); }
    try {
      List<String> used = new ArrayList<>();
      for (Object c : sim.getSolverStoppingCriterionManager().getObjects()) {
        if (Boolean.TRUE.equals(Reflect.tryCall(c, "getIsUsed"))) used.add(nm(c));
      }
      out.add(used.isEmpty() ? new String[] {"!", "No stopping criterion enabled: the job runs until killed"}
          : new String[] {"ok", plural(used.size(), "stopping criterion", "stopping criteria") + " enabled", String.join(", ", used)});
    } catch (Throwable t) { out.add(new String[] {"na", "Stopping criteria", reason(t)}); }
    try {
      AutoSave as = sim.getSimulationIterator().getAutoSave();
      Object on = Reflect.tryCall(as.getStarUpdate(), "getEnabled");
      if (on == null) on = Reflect.tryCall(as.getStarUpdate(), "isEnabled");
      Object max = Reflect.tryCall(as, "getMaxAutosavedFiles");
      if (!Boolean.TRUE.equals(on)) out.add(new String[] {"!", "Auto-save off: nothing is saved before the end of the job"});
      else if (max instanceof Number && ((Number) max).intValue() == 0) out.add(new String[] {"!", "Auto-save keeps every file (maximum files = 0)"});
      else out.add(new String[] {"ok", "Auto-save on" + (max instanceof Number ? ", keeps " + plural(((Number) max).intValue(), "file", "files") : "")});
    } catch (Throwable t) { out.add(new String[] {"na", "Auto-save", reason(t)}); }
    try {
      int n = 0;
      for (Object r : sim.getReportManager().getObjects()) if (nm(r).startsWith("r_")) n++;
      out.add(n > 0 ? new String[] {"ok", plural(n, "standard report", "standard reports") + " (r_*)"}
          : new String[] {"!", "No standard reports (r_*). Add them in Reports > Predefined."});
    } catch (Throwable t) { out.add(new String[] {"na", "Standard reports", reason(t)}); }
    try {
      int def = 0, mism = 0, nopre = 0, noIf = 0;
      for (NameRow x : nameRows()) {
        if (x.state.startsWith("default name")) def++;
        else if ("not in an interface".equals(x.issue)) noIf++;
        else if (x.kind.equals("boundary") && x.state.startsWith("no type prefix")) nopre++;
        else if (x.kind.equals("boundary") && x.problem) mism++;
      }
      out.add(mism > 0 ? new String[] {"!", plural(mism, "boundary type does", "boundary types do") + " not match the name prefix. Fix in Names."}
          : new String[] {"ok", "Boundary types match the name prefixes"});
      if (noIf > 0) out.add(new String[] {"!", plural(noIf, "IF_ boundary", "IF_ boundaries") + " in no interface. Fix in Names."});
      if (nopre > 0) out.add(new String[] {"!", plural(nopre, "boundary", "boundaries") + " without a type prefix. Fix in Names."});
      if (def > 0) out.add(new String[] {"!", plural(def, "object", "objects") + " with a default name. Fix in Names."});
    } catch (Throwable t) { out.add(new String[] {"na", "Names", reason(t)}); }
    try {   // report surfaces
      Map<String, Object> reps = new LinkedHashMap<>();
      for (Object r : sim.getReportManager().getObjects()) reps.put(nm(r), r);
      List<String> empty = new ArrayList<>(), miss = new ArrayList<>(), notNet = new ArrayList<>();
      for (Map.Entry<String, Object> e : reps.entrySet()) {
        String rc = cls(e.getValue());
        if (rc.contains("Expression") || rc.contains("Statistics")) continue;   // computed from other reports
        if (e.getKey().startsWith("r_") && Reflect.tryCall(e.getValue(), "getParts") != null && partsOf(e.getValue()).isEmpty()) empty.add(e.getKey());
      }
      Map<String, List<Boundary>> bc = boundariesByToken();
      for (String[] d : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) {
        if (d[0] == null || d[4] == null) continue;
        String nm0 = d[0].trim(), sf = d[4].trim();
        Object rep0 = reps.get(nm0);
        if (rep0 == null || sf.isEmpty() || sf.equals("REGIONS") || "expression".equalsIgnoreCase(d[2] == null ? "" : d[2].trim())) continue;
        Set<Object> have = new HashSet<>(partsOf(rep0));
        if (have.isEmpty()) continue;
        int k = 0;
        for (String tk : sf.split("\\+")) for (Boundary b : bc.getOrDefault(tk.trim(), Collections.emptyList())) if (!have.contains(b)) k++;
        if (k > 0) miss.add(nm0 + " (+" + k + ")");
      }
      Object net = reps.get("r_mdot_net");
      if (net != null) {
        Set<Object> have = new HashSet<>(partsOf(net));
        for (Region r : sim.getRegionManager().getRegions()) {
          if (isSolid(r)) continue;
          for (Boundary b : r.getBoundaryManager().getBoundaries()) {
            String c = cls(b.getBoundaryType());
            if (c.equals("WallBoundary") || c.equals("SymmetryBoundary") || isInterfaceBoundary(b) || inInterface(b) || have.contains(b)) continue;
            notNet.add(nm(b));
          }
        }
      }
      if (!empty.isEmpty()) out.add(new String[] {"!", plural(empty.size(), "report", "reports") + " with no surfaces", String.join(", ", empty)});
      if (!miss.isEmpty()) out.add(new String[] {"!", plural(miss.size(), "standard report misses", "standard reports miss")
          + " new surfaces. Add them in Reports > Predefined.", String.join(", ", miss)});
      if (!notNet.isEmpty()) out.add(new String[] {"!", plural(notNet.size(), "flow boundary", "flow boundaries") + " not in r_mdot_net",
          String.join(", ", notNet)});
      if (empty.isEmpty() && miss.isEmpty() && notNet.isEmpty()) out.add(new String[] {"ok", "Report surfaces up to date"});
    } catch (Throwable t) { out.add(new String[] {"na", "Report surfaces", reason(t)}); }
    try {
      List<String> noCont = new ArrayList<>();
      for (Region r : sim.getRegionManager().getRegions()) if (r.getPhysicsContinuum() == null) noCont.add(nm(r));
      out.add(noCont.isEmpty() ? new String[] {"ok", "Every region has a physics continuum"}
          : new String[] {"!", plural(noCont.size(), "region", "regions") + " without a physics continuum", String.join(", ", noCont)});
    } catch (Throwable t) { out.add(new String[] {"na", "Physics continua", reason(t)}); }
    out.add(findParam(P_RUN) != null ? new String[] {"ok", "Run number in the simulation (" + P_RUN + ")"}
        : new String[] {"!", "No run number in the simulation. Save as new run first."});
    return out;
  }

  // =====================================================================================================
  // Tracker
  // =====================================================================================================

  /** Tracker columns. ID is <project>.v<nnn>, shown as R<nnn>, and "based on" holds such an ID. comment and status
   *  are edited in the tracker; the other columns are read from the run folders. */
  static final String[] TRACKER_COLS = {"ID", "comment", "status", "based on", "description", "saved", "file"};

  static final int COL_ID = 0, COL_COMMENT = 1, COL_STATUS = 2, COL_BASED = 3, COL_DESC = 4, COL_SAVED = 5, COL_FILE = 6;

  /** Tracker rows of a project, one per run. The file column holds the newest .sim of the run. */
  static List<String[]> studyRows(Path study) {
    List<String[]> rows = new ArrayList<>();
    String name = study.getFileName().toString();
    Map<Integer, List<Path>> files = studyFiles(study);
    Map<Integer, Path> recs = runRecords(study);
    Set<Integer> runs = new TreeSet<>(files.keySet());
    runs.addAll(recs.keySet());
    String desc = readIdentity(studyFile(study)).getOrDefault("description", "");
    for (int n : runs) {
      Map<String, String> r0 = recs.containsKey(n) ? readIdentity(recs.get(n)) : new HashMap<>();
      List<Path> fs = files.getOrDefault(n, Collections.emptyList());
      String[] r = new String[TRACKER_COLS.length];
      Arrays.fill(r, "");
      r[COL_ID] = name + ".v" + String.format(Locale.ROOT, "%03d", n);
      r[COL_COMMENT] = r0.getOrDefault("comment", "");
      r[COL_STATUS] = r0.getOrDefault("status", "");
      Matcher b = Pattern.compile("^R([0-9]{3,4})$").matcher(r0.getOrDefault("based_on", ""));
      r[COL_BASED] = b.matches() ? name + ".v" + String.format(Locale.ROOT, "%03d", Integer.parseInt(b.group(1))) : r0.getOrDefault("based_on", "");
      r[COL_DESC] = desc;
      Path last = fs.isEmpty() ? null : fs.get(fs.size() - 1);
      if (last != null) {
        r[COL_SAVED] = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(mtime(last)));
        r[COL_FILE] = study.relativize(last).toString().replace('\\', '/');
      } else {
        r[COL_SAVED] = r0.getOrDefault("created", "");
        r[COL_FILE] = r0.getOrDefault("file", "");
      }
      rows.add(r);
    }
    return rows;
  }

  static String caseOf(String versionId) {
    int i = versionId.lastIndexOf(".v");
    return i < 0 ? versionId : versionId.substring(0, i);
  }

  static String verOf(String versionId) {
    int i = versionId.lastIndexOf(".v");
    return i < 0 ? "" : versionId.substring(i + 2);
  }

  /** True when hidden_v<nnn>=yes, or hidden=yes in the project file (older projects). */
  static boolean isHidden(Map<String, String> id, String v) {
    return "yes".equals(id.get("hidden")) || "yes".equals(id.get("hidden_v" + v));
  }

  static Path fileOf(Path dir, String[] r) {
    return dir.resolve(r[COL_FILE]);
  }

  /** Sets or removes hidden=yes in the run.txt of run v, or in the project file when v is null. */
  static void setHidden(Path dir, String caseId, String v, boolean hide) throws IOException {
    Path f = v == null ? studyFile(dir) : runRecord(dir, Integer.parseInt(v));
    Map<String, String> m = readIdentity(f);
    if (hide) m.put("hidden", "yes"); else m.remove("hidden");
    Fs.write(f, identityText(m));
  }

  static final String[] STATUSES = {"", "planned", "meshing", "running", "diverged", "done", "dropped"};   // "reported" of older projects is still coloured

  /** Tracker rows from the files only, without the simulation. */
  static List<String[]> trackerRows(Path dir) {
    return studyRows(dir);
  }

  /** Opens the tracker window for the project of the open run, or of a chosen folder. In batch, logs the run count. */
  void toolTracker() throws IOException {
    CaseInfo c = caseOrNull();
    Path dir = c != null ? c.caseDir : projectDirToOpen();
    Fs.allow(dir);
    List<String[]> rows = trackerRows(dir);
    if (!gui) {
      log.line("tracker: " + rows.size() + " run(s) in " + dir);
      return;
    }
    log.line("tracker: " + rows.size() + " run(s) in " + dir + " (window open)");
    result("tracker open, " + rows.size() + " run(s)");
    final String openId = c == null ? null : c.caseDir.getFileName() + ".v" + String.format(Locale.ROOT, "%03d", c.nnn);
    Ui.edt(() -> {
      TrackerWindow t = new TrackerWindow(dir, openId);
      t.w.setLocationRelativeTo(Ui.owner());
      Env.track(t.w);
      t.w.setVisible(true);
      return null;
    });
  }

  /** Asks for a project folder, or a folder inside one, when the open simulation is not a run. */
  Path projectDirToOpen() {
    if (!gui) throw new Cancel("the open simulation is not a run of a project");
    String last = Env.pref("trackerDir");
    String p = sessionPath();
    Path start = last != null && Files.isDirectory(Paths.get(last)) ? Paths.get(last)
        : !p.isEmpty() && Paths.get(p).getParent() != null ? Paths.get(p).toAbsolutePath().getParent() : Paths.get(System.getProperty("user.home"));
    Path dir = Ui.chooseDir("Tracker: project folder (it holds " + STUDY_FILE + ")", start);
    Path st = isStudy(dir) ? dir : studyDirOf(dir.resolve("x"));
    if (st == null) throw new Cancel(dir + " is not a project folder (no " + STUDY_FILE + "): Save as new run creates one");
    Env.setPref("trackerDir", st.toString());
    return st;
  }

  /** Opens a .sim in this session as another simulation with its own tab. Returns null when it is already open. Slow,
   *  since it starts a server and loads the file, so never call it on the Swing thread. */
  static Simulation openSim(Path f) {
    if (isOpen(f)) return null;
    return new Simulation(f.toAbsolutePath().normalize().toString());
  }

  /** True when this .sim is open in this STAR-CCM+ session. */
  static boolean isOpen(Path f) {
    Path want = f.toAbsolutePath().normalize();
    for (Simulation s : SimulationManager.getSingleton().simulations()) {
      try {
        String p = s.getSessionPath();
        if (p != null && !p.isEmpty() && Paths.get(p).toAbsolutePath().normalize().equals(want)) return true;
      } catch (Throwable t) { /* a simulation without a file */ }
    }
    return false;
  }

  /** The star.coremodule.SimulationProcessObject of this .sim when it is open in its own tab, else null. */
  static Object simWindow(Path f) {
    try {
      Class<?> c = Class.forName("star.coremodule.SimulationProcessObject", true, StarSettings.class.getClassLoader());
      Object[] all = (Object[]) c.getMethod("activeSimulationProcessObjects").invoke(null);
      for (Object o : all) {
        Simulation s = (Simulation) c.getMethod("getSimulation").invoke(o);
        String p = s == null ? null : s.getSessionPath();
        if (p != null && !p.isEmpty() && Fs.same(Paths.get(p), f)) return o;
      }
    } catch (Throwable t) { /* no STAR-CCM+ window (batch) */ }
    return null;
  }

  /** Shows the STAR-CCM+ Load Simulation dialog (star.coremodule.ui.OpenOptionsDialog) with this file filled in.
   *  show = false only checks that the class and methods exist (batch test). Swing thread only when shown. */
  static void loadDialog(Path f, boolean show) throws Exception {
    Class<?> c = Class.forName("star.coremodule.ui.OpenOptionsDialog", true, StarSettings.class.getClassLoader());
    java.lang.reflect.Method set = c.getMethod("setSimFile", String.class), open = null;
    for (java.lang.reflect.Method m : c.getMethods()) {
      if (m.getName().equals("show") && m.getParameterCount() == 1 && !m.getParameterTypes()[0].isPrimitive()) open = m;
    }
    if (open == null) throw new NoSuchMethodException("OpenOptionsDialog.show(RootProcessObject)");
    java.lang.reflect.Constructor<?> k = c.getConstructor(String.class, boolean.class, boolean.class);
    if (!show) return;
    Object d = k.newInstance("Load Simulation", true, true);   // as File > Load: start a server, browsing allowed
    set.invoke(d, f.toAbsolutePath().normalize().toString());
    open.invoke(d, (Object) null);
  }

  /** Tracker colours of a status as {background, text}, or null. */
  static java.awt.Color[] statusColors(String s) {
    switch (s == null ? "" : s) {
      case "planned": return new java.awt.Color[] {new java.awt.Color(0xEC, 0xEF, 0xF3), new java.awt.Color(0x4A, 0x55, 0x63)};
      case "meshing": return new java.awt.Color[] {new java.awt.Color(0xFF, 0xF1, 0xD6), new java.awt.Color(0x8A, 0x5A, 0x00)};
      case "running": return new java.awt.Color[] {new java.awt.Color(0xDC, 0xEB, 0xFF), new java.awt.Color(0x1F, 0x4E, 0x9A)};
      case "done": return new java.awt.Color[] {new java.awt.Color(0xDD, 0xF2, 0xDF), new java.awt.Color(0x2E, 0x6B, 0x2E)};
      case "reported": return new java.awt.Color[] {new java.awt.Color(0xEB, 0xE3, 0xF7), new java.awt.Color(0x5B, 0x3A, 0x8C)};
      case "dropped": return new java.awt.Color[] {new java.awt.Color(0xEE, 0xEE, 0xEE), new java.awt.Color(0x88, 0x88, 0x88)};
      case "diverged": return new java.awt.Color[] {new java.awt.Color(0xFD, 0xE2, 0xE0), new java.awt.Color(0xB4, 0x23, 0x18)};
      default: return null;
    }
  }

  /** "2026-11-11 22:52" -> "11 Nov 22:52" (this year) or "11 Nov 2025". */
  static String shortDate(String iso) {
    try {
      Date d = new SimpleDateFormat("yyyy-MM-dd HH:mm").parse(iso);
      boolean thisYear = new SimpleDateFormat("yyyy").format(d).equals(new SimpleDateFormat("yyyy").format(new Date()));
      return new SimpleDateFormat(thisYear ? "d MMM HH:mm" : "d MMM yyyy", Locale.ENGLISH).format(d);
    } catch (Exception e) {
      return iso == null ? "" : iso;
    }
  }

  /** Display label of a run file: its name and, for a file written by a run, its iteration. "" for other files. */
  static String fileLabel(String file) {
    String f = file == null ? "" : file.substring(file.lastIndexOf('/') + 1);
    Matcher r = RUN_FILE.matcher(f);
    if (r.matches()) {
      String it = iterOf(f);
      return (r.group(2) == null ? "" : r.group(2)) + (it.isEmpty() ? "" : (r.group(2) == null ? "" : "  \u00B7  ") + "it " + it);
    }
    return "";
  }

  static String html(String s) {
    return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  /** Painted icons for the tracker actions, so they look the same on Windows and RHEL. kind: 0 results, 1 folder,
   *  2 copy, 4 hide, 5 show. */
  static javax.swing.Icon actionIcon(final int kind) {
    return new javax.swing.Icon() {
      @Override public int getIconWidth() { return 18; }
      @Override public int getIconHeight() { return 18; }
      @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.translate(x, y);
        g.setColor(c != null && !c.isEnabled() ? new java.awt.Color(0xC4, 0xCA, 0xD2) : new java.awt.Color(0x4A, 0x55, 0x63));
        g.setStroke(new java.awt.BasicStroke(1.5f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
        switch (kind) {
          case 0:
            g.fillRect(3, 10, 3, 5); g.fillRect(8, 6, 3, 9); g.fillRect(13, 3, 3, 12);
            g.drawLine(2, 16, 16, 16);
            break;
          case 1:
            g.drawPolyline(new int[] {2, 2, 7, 9, 16, 16, 2}, new int[] {15, 4, 4, 6, 6, 15, 15}, 7);
            break;
          case 2:
            g.drawRoundRect(6, 6, 9, 10, 2, 2);
            g.drawPolyline(new int[] {12, 12, 3, 3, 6}, new int[] {4, 2, 2, 12, 12}, 5);
            break;
          default:
            g.draw(new java.awt.geom.QuadCurve2D.Double(2, 9, 9, 2, 16, 9));
            g.draw(new java.awt.geom.QuadCurve2D.Double(2, 9, 9, 16, 16, 9));
            g.drawOval(7, 7, 4, 4);
            if (kind == 4) g.drawLine(3, 15, 15, 3);
        }
        g.dispose();
      }
    };
  }

  /** Family tree of the runs: generations from left to right, each card right of the run it is based on. Used by the
   *  tracker and by Save as new run, where ghost = {id, name, parent id} is drawn as a dashed card for the new run. */
  static final class RunTree extends javax.swing.JComponent implements javax.swing.Scrollable {
    private static final long serialVersionUID = 1L;
    static final int CW = 172, CH = 54, HG = 50, VG = 16, M = 20;
    java.util.function.Supplier<List<String[]>> source = ArrayList::new;
    java.util.function.Function<String, String> shown = x -> x;
    java.util.function.BiConsumer<String, Integer> onClick;
    /** Called on right click with (id, event). */
    java.util.function.BiConsumer<String, java.awt.event.MouseEvent> onMenu;
    /** All runs including hidden ones, used to link a run with a hidden parent to the nearest shown ancestor. */
    java.util.function.Supplier<List<String[]>> lineage;
    /** Hidden runs, drawn faded. */
    java.util.function.Predicate<String> isHidden = x -> false;
    /** Runs drawn faded because the filters of the window leave them out. */
    java.util.function.Predicate<String> isDimmed = x -> false;
    /** Starred runs, drawn with a star. */
    java.util.function.Predicate<String> isStarred = x -> false;
    final Set<String> bridged = new HashSet<>();   // runs linked past hidden runs, drawn dashed
    String openId, picked;
    String[] ghost;
    final Map<String, java.awt.Rectangle> box = new LinkedHashMap<>();
    final Map<String, String> parent = new HashMap<>();
    final Map<String, String[]> byId = new HashMap<>();
    static final java.awt.Color INK = new java.awt.Color(0x1D, 0x27, 0x33), EDGE = new java.awt.Color(0xC3, 0xCB, 0xD5),
        FRAME = new java.awt.Color(0xD5, 0xD9, 0xDE);
    static final double ZOOM_MIN = 0.2, ZOOM_MAX = 2.0;
    /** Drawing scale. The cards are laid out at scale 1 (box, base size); mouse positions are divided by zoom. */
    double zoom = 1.0;
    int baseW = M, baseH = M;
    Runnable onZoom;   // called after the zoom changes, e.g. to update a percentage label

    // Scrollable: the tree fills the viewport when it is smaller, so that it can be drawn centred
    @Override public java.awt.Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
    @Override public int getScrollableUnitIncrement(java.awt.Rectangle r, int o, int d) { return 16; }
    @Override public int getScrollableBlockIncrement(java.awt.Rectangle r, int o, int d) { return o == javax.swing.SwingConstants.VERTICAL ? r.height : r.width; }
    @Override public boolean getScrollableTracksViewportWidth() { return getParent() instanceof javax.swing.JViewport && getParent().getWidth() > getPreferredSize().width; }
    @Override public boolean getScrollableTracksViewportHeight() { return getParent() instanceof javax.swing.JViewport && getParent().getHeight() > getPreferredSize().height; }

    /** Offset of the drawing when the tree is smaller than the component (centred). */
    int offX() { return Math.max(0, (getWidth() - (int) Math.ceil(baseW * zoom)) / 2); }
    int offY() { return Math.max(0, (getHeight() - (int) Math.ceil(baseH * zoom)) / 2); }

    /** Box of a card in component coordinates (zoom and centring applied). */
    java.awt.Rectangle shownBox(String id) {
      java.awt.Rectangle b = id == null ? null : box.get(id);
      if (b == null) return null;
      return new java.awt.Rectangle(offX() + (int) (b.x * zoom), offY() + (int) (b.y * zoom), (int) Math.ceil(b.width * zoom), (int) Math.ceil(b.height * zoom));
    }

    void scrollToPicked() {
      java.awt.Rectangle b = shownBox(picked);
      if (b != null) scrollRectToVisible(new java.awt.Rectangle(b.x - 24, b.y - 24, b.width + 48, b.height + 48));
    }

    /** Neighbour card for the arrow keys: LEFT the parent, RIGHT the first child, UP and DOWN the next card above or
     *  below in the same column. */
    String neighbour(String id, String key) {
      java.awt.Rectangle b = id == null ? null : box.get(id);
      if (b == null) return box.isEmpty() ? null : box.keySet().iterator().next();
      if (key.equals("LEFT")) return parent.get(id);
      String best = null;
      int bestD = Integer.MAX_VALUE;
      for (Map.Entry<String, java.awt.Rectangle> e : box.entrySet()) {
        java.awt.Rectangle c = e.getValue();
        int d;
        if (key.equals("RIGHT")) {
          if (!id.equals(parent.get(e.getKey()))) continue;
          d = c.y;
        } else {
          if (c.x != b.x || e.getKey().equals(id)) continue;
          d = key.equals("UP") ? b.y - c.y : c.y - b.y;
          if (d <= 0) continue;
        }
        if (d < bestD) { bestD = d; best = e.getKey(); }
      }
      return best;
    }

    RunTree() {
      setOpaque(true);
      setFocusable(true);
      setBackground(java.awt.Color.WHITE);
      javax.swing.ToolTipManager.sharedInstance().registerComponent(this);
      addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) { requestFocusInWindow(); menu(e); }
        @Override public void mouseReleased(java.awt.event.MouseEvent e) { menu(e); }
        void menu(java.awt.event.MouseEvent e) {
          if (!e.isPopupTrigger() || onMenu == null) return;
          String id = at(e.getPoint());
          if (id == null || ghost != null && id.equals(ghost[0])) return;
          picked = id;
          repaint();
          onMenu.accept(id, e);
        }
        @Override public void mouseClicked(java.awt.event.MouseEvent e) {
          if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) return;
          String id = at(e.getPoint());
          if (id == null || onClick == null || ghost != null && id.equals(ghost[0])) return;
          picked = id;
          repaint();
          onClick.accept(id, e.getClickCount());
        }
      });
      addMouseWheelListener(e -> setZoom(zoom * Math.pow(1.15, -e.getWheelRotation()), e.getPoint()));   // dragging moves the view
      addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
        @Override public void mouseMoved(java.awt.event.MouseEvent e) {
          boolean hand = onClick != null && at(e.getPoint()) != null;
          setCursor(java.awt.Cursor.getPredefinedCursor(hand ? java.awt.Cursor.HAND_CURSOR : java.awt.Cursor.DEFAULT_CURSOR));
        }
      });
      // dragging pans the view; a click without movement still selects a card
      final java.awt.Point[] grab = new java.awt.Point[2];   // mouse position on screen and view position at press
      addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) {
          javax.swing.JViewport vp = (javax.swing.JViewport) javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport.class, RunTree.this);
          if (vp == null) return;
          grab[0] = e.getLocationOnScreen();
          grab[1] = vp.getViewPosition();
        }
        @Override public void mouseReleased(java.awt.event.MouseEvent e) {
          grab[0] = null;
          setCursor(java.awt.Cursor.getDefaultCursor());
        }
      });
      addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
        @Override public void mouseDragged(java.awt.event.MouseEvent e) {
          javax.swing.JViewport vp = (javax.swing.JViewport) javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport.class, RunTree.this);
          if (vp == null || grab[0] == null) return;
          java.awt.Point now = e.getLocationOnScreen();
          int x = grab[1].x - (now.x - grab[0].x), y = grab[1].y - (now.y - grab[0].y);
          java.awt.Dimension view = getSize(), ext = vp.getExtentSize();
          x = Math.max(0, Math.min(x, Math.max(0, view.width - ext.width)));
          y = Math.max(0, Math.min(y, Math.max(0, view.height - ext.height)));
          setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.MOVE_CURSOR));
          vp.setViewPosition(new java.awt.Point(x, y));
        }
      });
    }

    String at(java.awt.Point p) {
      java.awt.Point q = new java.awt.Point((int) Math.floor((p.x - offX()) / zoom), (int) Math.floor((p.y - offY()) / zoom));
      for (Map.Entry<String, java.awt.Rectangle> e : box.entrySet()) if (e.getValue().contains(q)) return e.getKey();
      return null;
    }

    /** Sets the zoom and keeps the point 'at' (component coordinates, null: the view centre) under the mouse. */
    void setZoom(double z, java.awt.Point at) {
      z = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, z));
      if (Math.abs(z - zoom) < 1e-3) return;
      javax.swing.JViewport vp = (javax.swing.JViewport) javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport.class, this);
      java.awt.Point view = vp == null ? new java.awt.Point() : vp.getViewPosition();
      java.awt.Dimension ext = vp == null ? new java.awt.Dimension() : vp.getExtentSize();
      if (at == null) at = new java.awt.Point(view.x + ext.width / 2, view.y + ext.height / 2);
      double mx = (at.x - offX()) / zoom, my = (at.y - offY()) / zoom;   // model point under the mouse
      int sx = at.x - view.x, sy = at.y - view.y;  // its position in the viewport
      zoom = z;
      sizeToZoom();
      if (vp != null) {
        vp.validate();
        int x = (int) Math.round(mx * zoom) - sx, y = (int) Math.round(my * zoom) - sy;
        java.awt.Dimension d = getPreferredSize();
        vp.setViewPosition(new java.awt.Point(Math.max(0, Math.min(x, Math.max(0, d.width - ext.width))),
            Math.max(0, Math.min(y, Math.max(0, d.height - ext.height)))));
      }
      if (onZoom != null) onZoom.run();
    }

    /** Zoom that shows the whole tree in the view, between 50 % and 100 %. Below 50 % the cards are not readable:
     *  the tree is then shown at 50 % around the selected card. */
    void fit() {
      javax.swing.JViewport vp = (javax.swing.JViewport) javax.swing.SwingUtilities.getAncestorOfClass(javax.swing.JViewport.class, this);
      if (vp == null || baseW <= 0 || baseH <= 0) return;
      java.awt.Dimension ext = vp.getExtentSize();
      double z = Math.min(1.0, Math.min(ext.width / (double) baseW, ext.height / (double) baseH));
      zoom = Math.max(0.5, z);
      sizeToZoom();
      vp.validate();
      vp.setViewPosition(new java.awt.Point(0, 0));
      if (z < 0.5) scrollToPicked();
      if (onZoom != null) onZoom.run();
    }

    void sizeToZoom() {
      setPreferredSize(new java.awt.Dimension((int) Math.ceil(baseW * zoom), (int) Math.ceil(baseH * zoom)));
      revalidate();
      repaint();
    }

    @Override public String getToolTipText(java.awt.event.MouseEvent e) {
      String id = at(e.getPoint());
      String[] r = id == null ? null : byId.get(id);
      if (r == null) return null;
      String c = r[COL_COMMENT];
      return "<html><head><style>p{margin-top:0;margin-bottom:4px}ul,ol{margin-top:0;margin-bottom:4px;margin-left:16px}</style></head>"
          + "<body style='width:320px'><b>" + html(shown.apply(id)) + "</b>&nbsp;&nbsp;" + html(fileLabel(r[COL_FILE]))
          + "<br><font color='#6B7580'>" + html(r[COL_FILE]) + "</font>" + (c.trim().isEmpty() ? "" : "<br><br>" + Md.toHtml(c))
          + "</body></html>";
    }

    java.awt.Rectangle ghostBox() { return ghost == null ? null : shownBox(ghost[0]); }

    /** Places the cards: children in the next column, a parent centred on its children. */
    void relayout() {
      box.clear();
      parent.clear();
      byId.clear();
      bridged.clear();
      List<String> ids = new ArrayList<>();
      for (String[] r : source.get()) { ids.add(r[COL_ID]); byId.put(r[COL_ID], r); }
      Set<String> all = new HashSet<>(ids);
      Map<String, String> basedAll = new HashMap<>();
      if (lineage != null) for (String[] r : lineage.get()) basedAll.put(r[COL_ID], r[COL_BASED]);
      Map<String, List<String>> kids = new LinkedHashMap<>();
      List<String> roots = new ArrayList<>();
      for (String id : ids) {
        String b = byId.get(id)[COL_BASED];
        for (int k = 0; k < 50 && !b.isEmpty() && !all.contains(b) && basedAll.containsKey(b); k++) {   // skip hidden ancestors
          b = basedAll.get(b);
          if (all.contains(b)) bridged.add(id);
        }
        if (!b.isEmpty() && all.contains(b) && !b.equals(id)) {
          parent.put(id, b);
          kids.computeIfAbsent(b, k -> new ArrayList<>()).add(id);
        } else {
          roots.add(id);
        }
      }
      if (ghost != null) {
        if (ghost[2] != null && all.contains(ghost[2])) {
          parent.put(ghost[0], ghost[2]);
          kids.computeIfAbsent(ghost[2], k -> new ArrayList<>()).add(ghost[0]);
        } else {
          roots.add(ghost[0]);
        }
      }
      int[] slot = {0};
      Set<String> seen = new HashSet<>();
      for (String r : roots) place(r, 0, kids, slot, seen);
      for (String id : ids) if (!seen.contains(id)) place(id, 0, kids, slot, seen);   // runs in a based-on loop are drawn as roots
      int wMax = M, hMax = M;
      for (java.awt.Rectangle b : box.values()) { wMax = Math.max(wMax, b.x + b.width + M); hMax = Math.max(hMax, b.y + b.height + M); }
      baseW = wMax;
      baseH = hMax;
      sizeToZoom();
    }

    int place(String id, int depth, Map<String, List<String>> kids, int[] slot, Set<String> seen) {
      seen.add(id);
      List<Integer> ys = new ArrayList<>();
      for (String k : kids.getOrDefault(id, Collections.emptyList())) if (!seen.contains(k)) ys.add(place(k, depth + 1, kids, slot, seen));
      int cy = ys.isEmpty() ? M + slot[0]++ * (CH + VG) + CH / 2 : (ys.get(0) + ys.get(ys.size() - 1)) / 2;
      box.put(id, new java.awt.Rectangle(M + depth * (CW + HG), cy - CH / 2, CW, CH));
      return cy;
    }

    @Override protected void paintComponent(java.awt.Graphics g0) {
      java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
      g.setColor(java.awt.Color.WHITE);
      g.fillRect(0, 0, getWidth(), getHeight());
      g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
      g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
      g.setRenderingHint(java.awt.RenderingHints.KEY_FRACTIONALMETRICS, java.awt.RenderingHints.VALUE_FRACTIONALMETRICS_ON);
      g.translate(offX(), offY());
      g.scale(zoom, zoom);
      String gid = ghost == null ? null : ghost[0];
      java.awt.Stroke solid = new java.awt.BasicStroke(1.6f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND);
      java.awt.Stroke dash = new java.awt.BasicStroke(1.8f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND, 1f,
          new float[] {5f, 4f}, 0f);
      for (Map.Entry<String, String> e : parent.entrySet()) {
        java.awt.Rectangle a = box.get(e.getValue()), b = box.get(e.getKey());
        if (a == null || b == null) continue;
        boolean gh = e.getKey().equals(gid), over = bridged.contains(e.getKey());
        g.setStroke(gh || over ? dash : solid);
        g.setColor(gh ? Ui.BLUE : EDGE);
        double x1 = a.x + a.width, y1 = a.y + a.height / 2.0, x2 = b.x, y2 = b.y + b.height / 2.0, mx = (x1 + x2) / 2;
        g.draw(new java.awt.geom.CubicCurve2D.Double(x1, y1, mx, y1, mx, y2, x2, y2));
        g.fill(new java.awt.geom.Ellipse2D.Double(x2 - 3, y2 - 3, 6, 6));
      }
      Font f = getFont() == null ? new Font(Font.SANS_SERIF, Font.PLAIN, 12) : getFont();
      Font bold = f.deriveFont(Font.BOLD, 13f), small = f.deriveFont(Font.PLAIN, 11f);
      for (Map.Entry<String, java.awt.Rectangle> e : box.entrySet()) {
        String id = e.getKey();
        java.awt.Rectangle b = e.getValue();
        boolean gh = id.equals(gid);
        String[] r = byId.get(id);
        if (r == null && !gh) continue;
        String st = gh ? "" : r[COL_STATUS];
        java.awt.Color[] sc = statusColors(st);
        boolean hid = !gh && isHidden.test(id), dim = !gh && isDimmed.test(id), star = !gh && isStarred.test(id);
        java.awt.Composite comp0 = g.getComposite();
        if (hid || dim) g.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, dim ? 0.3f : 0.45f));
        boolean dropped = st.equals("dropped"), open = id.equals(openId), sel = id.equals(picked);
        java.awt.geom.RoundRectangle2D card = new java.awt.geom.RoundRectangle2D.Double(b.x, b.y, b.width, b.height, 12, 12);
        if (!gh) {
          g.setColor(new java.awt.Color(0, 0, 0, 18));
          g.fill(new java.awt.geom.RoundRectangle2D.Double(b.x + 1, b.y + 2, b.width, b.height, 12, 12));
        }
        g.setColor(gh ? Ui.PALE : dropped ? new java.awt.Color(0xF7, 0xF7, 0xF8) : java.awt.Color.WHITE);
        g.fill(card);
        if (!gh) {
          java.awt.Shape clip = g.getClip();
          g.clip(card);   // status colour band on the left
          g.setColor(sc == null ? FRAME : sc[1]);
          g.fillRect(b.x, b.y, 5, b.height);
          g.setClip(clip);
        }
        g.setColor(gh || sel ? Ui.BLUE : FRAME);
        g.setStroke(gh ? dash : new java.awt.BasicStroke(sel ? 2f : 1f));
        g.draw(card);
        int tx = b.x + 14, right = b.x + b.width - 10 - (open ? 14 : 0) - (star ? 14 : 0);
        String head = shown.apply(id), nm = gh ? ghost[1] : nameOf(r[COL_FILE]);
        String itx = gh ? "" : iterOf(r[COL_FILE]);
        {   // run number tag, then the name
          g.setFont(small.deriveFont(Font.BOLD));
          int tw = g.getFontMetrics().stringWidth(head);
          g.setColor(gh ? new java.awt.Color(0xD6, 0xE4, 0xF7) : new java.awt.Color(0xEC, 0xEF, 0xF3));
          g.fill(new java.awt.geom.RoundRectangle2D.Double(tx - 3, b.y + 8, tw + 8, 17, 6, 6));
          g.setColor(gh ? Ui.BLUE : new java.awt.Color(0x4A, 0x55, 0x63));
          g.drawString(head, tx + 1, b.y + 21);
          int nx = tx + tw + 11;
          g.setFont(bold);
          g.setColor(gh ? Ui.BLUE : dropped ? new java.awt.Color(0x9A, 0xA2, 0xAB) : INK);
          g.drawString(fit(g, nm == null || nm.isEmpty() ? "\u2026" : nm, right - nx), nx, b.y + 21);
        }
        if (open) {
          g.setColor(new java.awt.Color(0x2E, 0x9E, 0x4F));
          g.fillOval(b.x + b.width - 16, b.y + 13, 8, 8);
        }
        if (star) {
          g.setFont(bold);
          g.setColor(new java.awt.Color(0xE0, 0x9A, 0x10));
          g.drawString("\u2605", b.x + b.width - (open ? 32 : 20), b.y + 21);
        }
        int x2 = tx;
        if (sc != null) {
          g.setFont(small.deriveFont(Font.BOLD));
          int sw = g.getFontMetrics().stringWidth(st);
          g.setColor(sc[0]);
          g.fill(new java.awt.geom.RoundRectangle2D.Double(x2 - 3, b.y + 29, sw + 10, 16, 16, 16));
          g.setColor(sc[1]);
          g.drawString(st, x2 + 2, b.y + 41);
          x2 += sw + 14;
        }
        g.setFont(small);
        g.setColor(gh ? Ui.BLUE : Ui.MUTED);
        List<String> parts = new ArrayList<>();
        if (hid) parts.add("hidden");
        if (!itx.isEmpty()) parts.add("it " + itx);
        String cm = gh ? "" : Md.plain(r[COL_COMMENT]).replace(" / ", "  ").trim();
        if (!cm.isEmpty()) parts.add(cm);
        String line2 = gh ? "new run" : String.join("  \u00B7  ", parts);
        g.drawString(fit(g, line2, b.x + b.width - 8 - x2), x2, b.y + 41);
        g.setComposite(comp0);
      }
      if (box.isEmpty()) {
        g.setColor(Ui.MUTED);
        g.drawString("Nothing to show yet.", M, M + 20);
      }
      g.dispose();
    }

    static String fit(java.awt.Graphics2D g, String s, int w) {
      if (s == null || w <= 10) return "";
      java.awt.FontMetrics fm = g.getFontMetrics();
      if (fm.stringWidth(s) <= w) return s;
      while (s.length() > 1 && fm.stringWidth(s + "\u2026") > w) s = s.substring(0, s.length() - 1);
      return s + "\u2026";
    }
  }

  /** Default comment template with four headings, each with an empty bullet. */
  static final String COMMENT_TEMPLATE = "**Goal:**\n- \n**Changes:**\n- \n**Result:**\n- \n**Next:**\n- ";

  /** Formatting bar icon. kind 0 bold, 1 italic, 2 underline, 3 colour, 4 list, 5 template. Kinds 3 and 4 have a menu arrow. */
  static javax.swing.Icon fmtIcon(final int kind) {
    return new javax.swing.Icon() {
      @Override public int getIconWidth() { return kind >= 3 ? 26 : 18; }
      @Override public int getIconHeight() { return 18; }
      @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.translate(x, y);
        boolean on = c == null || c.isEnabled();
        java.awt.Color ink = on ? new java.awt.Color(0x33, 0x3B, 0x45) : new java.awt.Color(0xC4, 0xCA, 0xD2);
        g.setColor(ink);
        g.setStroke(new java.awt.BasicStroke(1.4f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
        String letter = kind == 0 ? "B" : kind == 1 ? "I" : kind == 2 ? "U" : kind == 3 ? "A" : null;
        if (letter != null) {
          Font f = kind == 1 ? new Font(Font.SERIF, Font.ITALIC | Font.BOLD, 15) : new Font(Font.SANS_SERIF, Font.BOLD, kind == 0 ? 14 : 13);
          if (kind == 2) f = new Font(Font.SANS_SERIF, Font.PLAIN, 13);
          g.setFont(f);
          java.awt.FontMetrics fm = g.getFontMetrics();
          g.drawString(letter, (18 - fm.stringWidth(letter)) / 2, kind == 3 ? 12 : 14);
          if (kind == 2) g.drawLine(5, 16, 13, 16);
          if (kind == 3) {   // the colour bar under the A
            g.setColor(on ? new java.awt.Color(0xC0, 0x39, 0x2B) : ink);
            g.fillRect(3, 14, 12, 3);
          }
        } else if (kind == 4) {   // three bullet lines
          for (int k = 0; k < 3; k++) {
            g.fillOval(2, 3 + 5 * k, 3, 3);
            g.drawLine(8, 4 + 5 * k, 16, 4 + 5 * k);
          }
        } else {   // template icon, a page with lines
          g.drawPolyline(new int[] {11, 4, 4, 14, 14, 11, 11, 14}, new int[] {2, 2, 16, 16, 5, 2, 5, 5}, 8);
          g.drawLine(7, 8, 11, 8);
          g.drawLine(7, 11, 11, 11);
          g.drawLine(7, 14, 9, 14);
        }
        if (kind >= 3) {   // menu arrow
          g.setColor(ink);
          g.fillPolygon(new int[] {20, 25, 22}, new int[] {8, 8, 11}, 3);
        }
        g.dispose();
      }
    };
  }

  /** Run icon with the "open" dot when open, followed by the pin star. */
  static javax.swing.Icon runIcon(boolean open, boolean pinned) { return starIcon(trackerIcon(open ? 2 : 3), pinned, true); }

  /** The icon followed by the pin star. With withStar false, the icon alone. */
  static javax.swing.Icon starIcon(final javax.swing.Icon first, final boolean pinned, final boolean withStar) {
    return new javax.swing.Icon() {
      @Override public int getIconWidth() { return withStar ? 28 : 12; }
      @Override public int getIconHeight() { return 12; }
      @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
        first.paintIcon(c, g0, x, y);
        if (!withStar) return;
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        java.awt.geom.Path2D.Double star = new java.awt.geom.Path2D.Double();
        for (int k = 0; k < 10; k++) {
          double r = k % 2 == 0 ? 6.0 : 2.6, a = -Math.PI / 2 + k * Math.PI / 5;
          double px = x + 22 + r * Math.cos(a), py = y + 6.5 + r * Math.sin(a);
          if (k == 0) star.moveTo(px, py); else star.lineTo(px, py);
        }
        star.closePath();
        if (pinned) {
          g.setColor(new java.awt.Color(0xE0, 0x9A, 0x10));
          g.fill(star);
        } else {
          g.setColor(new java.awt.Color(0xC4, 0xCA, 0xD2));
          g.draw(star);
        }
        g.dispose();
      }
    };
  }

  static javax.swing.Icon trackerIcon(final int kind) {
    return new javax.swing.Icon() {
      @Override public int getIconWidth() { return 12; }
      @Override public int getIconHeight() { return 12; }
      @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        if (kind == 0) {
          g.setColor(new java.awt.Color(0x55, 0x66, 0x77));
          g.fillPolygon(new int[] {x + 3, x + 9, x + 3}, new int[] {y + 1, y + 6, y + 11}, 3);
        } else if (kind == 1) {
          g.setColor(new java.awt.Color(0x55, 0x66, 0x77));
          g.fillPolygon(new int[] {x + 1, x + 11, x + 6}, new int[] {y + 3, y + 3, y + 9}, 3);
        } else if (kind == 2) {
          g.setColor(new java.awt.Color(0x2E, 0x8B, 0x3E));
          g.fillOval(x + 2, y + 2, 8, 8);
        }
        g.dispose();
      }
    };
  }

  /** Tracker window of a project. Edits are saved at once. The rows are read again from the project folder when the
   *  window gets focus. */
  final class TrackerWindow {
    static final int T_ID = 0, T_STATUS = 1, T_COMMENT = 2, T_BASED = 3, T_SAVED = 4;
    static final int T_FOLDER = 5;
    final String[] cols = {"Run", "Status", "Comment", "Based on", "Saved", "Folder"};
    int sortCol = T_ID;            // sort of the flat list
    boolean sortUp = true;
    javax.swing.table.TableColumn folderCol;
    final java.awt.Color caseBg = new java.awt.Color(0xF1, 0xF3, 0xF6), stripe = new java.awt.Color(0xFA, 0xFB, 0xFC),
        selBg = new java.awt.Color(0xDC, 0xE8, 0xF8), pale = new java.awt.Color(0xB8, 0xBE, 0xC6),
        grey = new java.awt.Color(0x6B, 0x75, 0x80), link = new java.awt.Color(0x1F, 0x4E, 0x9A),
        red = new java.awt.Color(0xB0, 0x20, 0x20), green = new java.awt.Color(0x2E, 0x6B, 0x2E);

    /** One table row: a sub-folder heading (r == null, folder relative to the project) or a run. caseId is the
     *  project. */
    final class Item {
      final String caseId, folder;
      final String[] r;
      Item(String caseId, String[] r) { this(caseId, r, null); }
      Item(String caseId, String[] r, String folder) { this.caseId = caseId; this.r = r; this.folder = folder; }
      boolean isFolder() { return r == null; }
      String key() { return r == null ? "folder:" + folder : r[COL_ID]; }
    }

    Path dir;
    final String openId;
    List<String[]> rows = new ArrayList<>();
    final Map<String, List<String[]>> byCase = new LinkedHashMap<>();
    final Map<String, Map<String, String>> ids = new HashMap<>();
    final Set<String> folded = new HashSet<>();                // folded sub-folders
    final Map<String, Integer> folderRuns = new HashMap<>();   // runs per sub-folder, without the hidden ones
    final Map<String, String> folderById = new HashMap<>();    // sub-folder of each run, read in rebuild
    /** Unticked: the list without sub-folder headings, in run order. Remembered per user. */
    final javax.swing.JCheckBox groupBox = new javax.swing.JCheckBox("Group by folder", !"1".equals(Env.pref("trackerFlat")));
    final List<Item> view = new ArrayList<>();
    final JDialog w;
    final JTable table;
    final javax.swing.table.AbstractTableModel model;
    final JTextField filter;
    final JComboBox<String> statusFilter = new JComboBox<>(new String[] {"All statuses", "Active (planned, meshing, running)",
        "Diverged", "Done", "Dropped", "No status"});
    /** Shows hidden runs, faded. Visible only when something is hidden. */
    final javax.swing.JToggleButton showHidden = new javax.swing.JCheckBox("Show hidden");
    final JButton clearFilter = Ui.link("Clear");
    final JButton undoBtn = Ui.link("Undo");
    Runnable undoAction;
    final JLabel summary = new JLabel(), message = new JLabel(" "), folderName = new JLabel(), headline = new JLabel(" "),
        areaLabel = new JLabel("Comment");
    /** Comment box. It shows formatted text, while the stored text uses marks such as **bold**. */
    final javax.swing.JTextPane live = new javax.swing.JTextPane() {
      private static final long serialVersionUID = 1L;
      @Override protected void paintComponent(java.awt.Graphics g) {
        super.paintComponent(g);
        if (getDocument().getLength() == 0 && !isFocusOwner() && !hint.isEmpty()) {   // placeholder hint
          g.setColor(new java.awt.Color(0xB8, 0xBE, 0xC6));
          g.setFont(getFont().deriveFont(Font.ITALIC));
          g.drawString(hint, getInsets().left, getInsets().top + g.getFontMetrics().getAscent());
        }
      }
    };
    String hint = "";
    static final String COLOUR = "simkitColour";   // attribute key for the text colour name
    String liveLoaded = "", liveNorm = "";   // text loaded into the box, and the box read back right after loading
    final javax.swing.undo.UndoManager undo = new javax.swing.undo.UndoManager();
    javax.swing.JSplitPane split;
    JPanel details;
    JScrollPane tableScroll;
    int hoverRow = -1;
    /** Status labels. They wrap to a second row when the details pane is narrow. */
    final JPanel chips = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 2)) {
      private static final long serialVersionUID = 1L;
      @Override public java.awt.Dimension getPreferredSize() {
        int width = getParent() == null || getParent().getWidth() <= 0 ? 480 : getParent().getWidth();
        int x = 4, y = 2, row = 0;
        for (java.awt.Component c : getComponents()) {
          java.awt.Dimension d = c.getPreferredSize();
          if (x > 4 && x + d.width + 4 > width) { y += row + 2; x = 4; row = 0; }
          x += d.width + 4;
          row = Math.max(row, d.height);
        }
        return new java.awt.Dimension(width, y + row + 2);
      }
      @Override public java.awt.Dimension getMaximumSize() { return getPreferredSize(); }
    };
    final java.awt.Color hoverBg = new java.awt.Color(0xF2, 0xF6, 0xFC);
    boolean editing = false;
    final List<JButton> fmtButtons = new ArrayList<>();   // enabled only when a single row is selected
    JPanel fmtBar;
    final JButton folderBtn = new JButton(actionIcon(1)), hideBtn = new JButton(actionIcon(4)),
        simBtn = new JButton("Open in STAR-CCM+..."), copyBtn = new JButton(actionIcon(2));
    boolean opening = false;
    final Set<String> pins = new LinkedHashSet<>();   // starred runs, per user

    String pinKey(String caseId) { return dir.resolve(caseId).toAbsolutePath().normalize().toString(); }

    boolean pinned(String caseId) { return pins.contains(pinKey(caseId)); }

    void togglePin(String caseId) {
      boolean on = !pins.remove(pinKey(caseId));
      if (on) pins.add(pinKey(caseId));
      Env.setPref("trackerPins", String.join("\n", pins));
      rebuild();
      say(shown(caseId) + (on ? " starred" : " unstarred"), grey);
    }
    String areaKey = null;   // run ID for a comment, "case:<project>" for the project description

    /** Display ID: R007 for a run, the project name for the project row. */
    String shown(String id) { return id.matches(".*\\.v[0-9]+$") ? runId(runOf(id)) : id; }

    TrackerWindow(Path dir0, String openId) {
      this.dir = dir0;
      this.openId = openId;
      for (String p : java.util.Objects.toString(Env.pref("trackerPins"), "").split("\n")) if (!p.trim().isEmpty()) pins.add(p.trim());
      model = new javax.swing.table.AbstractTableModel() {
        private static final long serialVersionUID = 1L;
        @Override public int getRowCount() { return view.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) {
          return cols[c] + (!groupBox.isSelected() && c == sortCol ? (sortUp ? "  \u25B2" : "  \u25BC") : "");
        }
        @Override public Object getValueAt(int row, int col) {
          Item it = view.get(row);
          if (it.isFolder()) return col == T_ID ? it.folder : "";
          if (col == T_FOLDER) return folderById.getOrDefault(it.r[COL_ID], "");
          switch (col) {
            case T_ID: return it.r[COL_ID];
            case T_STATUS: return it.r[COL_STATUS];
            case T_COMMENT: return it.r[COL_COMMENT];
            case T_BASED: return it.r[COL_BASED];
            default: return it.r[COL_SAVED];
          }
        }
        @Override public boolean isCellEditable(int row, int col) {   // status: labels and menu; comments: the box below
          return false;
        }
        @Override public void setValueAt(Object v, int row, int col) {
          Item it = view.get(row);
          String s = v == null ? "" : Fmt.oneLine(String.valueOf(v)).trim();
          if (it.isFolder()) return;
          if (col == T_STATUS) saveVersion(it.r, COL_STATUS, "status", s);
          else saveVersion(it.r, COL_COMMENT, "comment", s);
          fireTableRowsUpdated(row, row);
          showDetails();
        }
      };
      table = new JTable(model) {
        private static final long serialVersionUID = 1L;
        @Override public String getToolTipText(java.awt.event.MouseEvent e) {
          int row = rowAtPoint(e.getPoint());
          if (row >= 0 && columnAtPoint(e.getPoint()) == T_ID && !view.get(row).isFolder() && onRunStar(row, e)) {
            return pinned(view.get(row).r[COL_ID]) ? "Starred: click to remove the star (for you only)" : "Star: keep this run on top (for you only)";
          }
          return super.getToolTipText(e);
        }
        @Override protected void paintComponent(java.awt.Graphics g) {
          super.paintComponent(g);
          if (getRowCount() > 0) return;
          String t = filtering() ? "No run matches the filter. Esc in the filter clears it." : rows.isEmpty() ? "No run in this project yet." : "";
          g.setColor(pale);
          g.drawString(t, Math.max(8, (getWidth() - g.getFontMetrics().stringWidth(t)) / 2), 40);
        }
      };
      table.setRowHeight(26);
      table.setShowVerticalLines(false);
      table.setShowHorizontalLines(false);   // stripes and folder headings separate the rows
      table.setIntercellSpacing(new java.awt.Dimension(0, 0));
      table.setFillsViewportHeight(true);
      table.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
      table.getTableHeader().setReorderingAllowed(false);
      ((javax.swing.table.DefaultTableCellRenderer) table.getTableHeader().getDefaultRenderer())
          .setHorizontalAlignment(javax.swing.SwingConstants.LEFT);
      int[] widths = {230, 105, 0, 130, 115, 120};
      for (int i = 0; i < widths.length; i++) {
        if (widths[i] == 0) { table.getColumnModel().getColumn(i).setPreferredWidth(600); continue; }
        table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getColumnModel().getColumn(i).setMinWidth(widths[i] - 30);
        table.getColumnModel().getColumn(i).setMaxWidth(widths[i] + 120);
      }
      table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
      table.getActionMap().put("copy", new javax.swing.AbstractAction() {   // Ctrl+C copies ID and path of the selected rows
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { copyLinks(); }
      });
      folderCol = table.getColumnModel().getColumn(T_FOLDER);
      table.getTableHeader().addMouseListener(new java.awt.event.MouseAdapter() {   // flat list: a header click sorts
        @Override public void mouseClicked(java.awt.event.MouseEvent e) {
          if (groupBox.isSelected()) return;
          int c = table.convertColumnIndexToModel(table.columnAtPoint(e.getPoint()));
          if (c < 0) return;
          sortUp = c != sortCol || !sortUp;
          sortCol = c;
          rebuild();
          table.getTableHeader().repaint();
        }
      });
      table.setDefaultRenderer(Object.class, new Cells());
      table.getColumnModel().getColumn(T_STATUS).setCellRenderer(new Badge());
      table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showDetails(); });
      table.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) { popup(e); }
        @Override public void mouseReleased(java.awt.event.MouseEvent e) { popup(e); }
        @Override public void mouseClicked(java.awt.event.MouseEvent e) {
          int row = table.rowAtPoint(e.getPoint()), col = table.columnAtPoint(e.getPoint());
          if (row < 0 || !javax.swing.SwingUtilities.isLeftMouseButton(e)) return;
          Item it = view.get(row);
          if (col == T_COMMENT && e.getClickCount() == 2) startEdit();
          else if (!it.isFolder() && col == T_ID && onRunStar(row, e)) togglePin(it.r[COL_ID]);
          else if (!it.isFolder() && col == T_ID && e.getClickCount() == 2) openSelected();
          else if (it.isFolder() && (col == T_ID || e.getClickCount() == 2)) toggle(it.folder);
          else if (!it.isFolder() && col == T_BASED && byId(it.r[COL_BASED]) != null) jumpTo(it.r[COL_BASED]);
        }
      });
      table.addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
        @Override public void mouseMoved(java.awt.event.MouseEvent e) {
          int row = table.rowAtPoint(e.getPoint()), col = table.columnAtPoint(e.getPoint());
          boolean hand = row >= 0 && (view.get(row).isFolder() && col == T_ID
              || !view.get(row).isFolder() && col == T_BASED && byId(view.get(row).r[COL_BASED]) != null
              || !view.get(row).isFolder() && col == T_ID && onRunStar(row, e));
          table.setCursor(java.awt.Cursor.getPredefinedCursor(hand ? java.awt.Cursor.HAND_CURSOR : java.awt.Cursor.DEFAULT_CURSOR));
          if (row != hoverRow) { hoverRow = row; table.repaint(); }   // hover highlight
        }
      });
      table.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mouseExited(java.awt.event.MouseEvent e) { hoverRow = -1; table.repaint(); }
      });
      // Keys: arrows move, Enter opens, F2 edits, Space pins, Left and Right fold and unfold, Ctrl+F filters.
      keyOn(table, "ENTER", this::openSelected);
      keyOn(table, "F2", this::startEdit);
      keyOn(table, "DELETE", this::hideOrShow);
      keyOn(table, "SPACE", () -> {
        Item it = current();
        if (it == null) return;
        if (!it.isFolder()) togglePin(it.r[COL_ID]);   // only runs can be starred
      });
      keyOn(table, "LEFT", () -> { Item it = current(); if (it != null && it.isFolder() && !folded.contains(it.folder)) toggleKeep(it.folder); });
      keyOn(table, "RIGHT", () -> { Item it = current(); if (it != null && it.isFolder() && folded.contains(it.folder)) toggleKeep(it.folder); });

      filter = new JTextField(18) {
        private static final long serialVersionUID = 1L;
        @Override protected void paintComponent(java.awt.Graphics g) {
          super.paintComponent(g);
          if (getText().isEmpty() && !isFocusOwner()) {
            g.setColor(pale);
            java.awt.Insets in = getInsets();
            g.drawString("Filter: run, name, comment", in.left + 2, in.top + g.getFontMetrics().getAscent() + 1);
          }
        }
      };
      filter.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
        @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { rebuild(); }
        @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { rebuild(); }
        @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { rebuild(); }
      });
      filter.addFocusListener(new java.awt.event.FocusAdapter() {
        @Override public void focusGained(java.awt.event.FocusEvent e) { filter.repaint(); }
        @Override public void focusLost(java.awt.event.FocusEvent e) { filter.repaint(); }
      });
      statusFilter.addActionListener(e -> rebuild());
      showHidden.setToolTipText("Show the hidden runs, faded (the files are not changed)");
      showHidden.setFocusable(false);
      showHidden.addActionListener(e -> rebuild());
      undoBtn.setVisible(false);
      undoBtn.addActionListener(e -> {
        Runnable u = undoAction;
        undoAction = null;
        undoBtn.setVisible(false);
        if (u != null) u.run();
      });

      live.setFont(table.getFont());
      live.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
      live.getDocument().addUndoableEditListener(undo);
      live.addFocusListener(new java.awt.event.FocusAdapter() {
        @Override public void focusGained(java.awt.event.FocusEvent e) { if (areaKey != null) editing = true; live.repaint(); }
        @Override public void focusLost(java.awt.event.FocusEvent e) {
          flushArea();
          if (!e.isTemporary()) editing = false;
        }
      });
      bind(live, "ctrl B", () -> style(javax.swing.text.StyleConstants.Bold));
      bind(live, "ctrl I", () -> style(javax.swing.text.StyleConstants.Italic));
      bind(live, "ctrl U", () -> style(javax.swing.text.StyleConstants.Underline));
      bind(live, "ESCAPE", this::endEdit);
      bind(live, "ENTER", this::newLine);
      bind(live, "SPACE", this::space);
      bind(live, "ctrl Z", () -> { if (undo.canUndo()) undo.undo(); });
      bind(live, "ctrl Y", () -> { if (undo.canRedo()) undo.redo(); });
      JPanel bar = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 2, 0));
      final javax.swing.JPopupMenu colours = new javax.swing.JPopupMenu();
      for (Map.Entry<String, String> c : Md.COLORS.entrySet()) {
        javax.swing.JMenuItem mi = new javax.swing.JMenuItem("<html><font color='" + c.getValue() + "'>&#9632;&nbsp;"
            + c.getKey().substring(0, 1).toUpperCase(Locale.ROOT) + c.getKey().substring(1) + "</font></html>");
        mi.addActionListener(e -> fmt(() -> colour(c.getKey())));
        colours.add(mi);
      }
      javax.swing.JMenuItem noColour = new javax.swing.JMenuItem("No colour");
      noColour.addActionListener(e -> fmt(() -> colour(null)));
      colours.addSeparator();
      colours.add(noColour);
      final javax.swing.JPopupMenu lists = new javax.swing.JPopupMenu();
      Object[][] listItems = {{"\u2022  Bullets", Boolean.FALSE}, {"1.  Numbered", Boolean.TRUE}, {"No list", null}};
      for (Object[] li : listItems) {
        javax.swing.JMenuItem mi = new javax.swing.JMenuItem((String) li[0]);
        final Boolean numbered = (Boolean) li[1];
        mi.addActionListener(e -> fmt(() -> list(numbered)));
        if (numbered == null) lists.addSeparator();
        lists.add(mi);
      }
      final javax.swing.JPopupMenu templates = new javax.swing.JPopupMenu();
      javax.swing.JMenuItem tIns = new javax.swing.JMenuItem("Insert template");
      tIns.addActionListener(e -> fmt(this::template));
      javax.swing.JMenuItem tMine = new javax.swing.JMenuItem("Use this comment as my template");
      tMine.setToolTipText("Write the template in the box (headings, bullets, colours), then choose this. For you only.");
      tMine.addActionListener(e -> fmt(this::saveTemplate));
      javax.swing.JMenuItem tBack = new javax.swing.JMenuItem("Back to the standard template");
      tBack.addActionListener(e -> {
        Env.setPref("trackerTemplate", "");
        say("Template: the standard one again", grey);
      });
      templates.add(tIns);
      templates.addSeparator();
      templates.add(tMine);
      templates.add(tBack);
      // button groups: B I U A | list | template
      Object[][] tools = {{0, "Bold (Ctrl+B)", (Runnable) () -> fmt(() -> style(javax.swing.text.StyleConstants.Bold))},
          {1, "Italic (Ctrl+I)", (Runnable) () -> fmt(() -> style(javax.swing.text.StyleConstants.Italic))},
          {2, "Underline (Ctrl+U)", (Runnable) () -> fmt(() -> style(javax.swing.text.StyleConstants.Underline))},
          {3, "Text colour", colours},
          {-1, null, null},
          {4, "List: bullets or numbered (or type - and a space at the start of a line)", lists},
          {-1, null, null},
          {5, "Template: insert it, or make this comment your own template", templates}};
      for (Object[] t : tools) {
        if ((Integer) t[0] < 0) {   // group separator
          javax.swing.JSeparator sep = new javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL);
          sep.setPreferredSize(new java.awt.Dimension(9, 18));
          bar.add(sep);
          continue;
        }
        final JButton b = new JButton(fmtIcon((Integer) t[0]));
        b.setToolTipText((String) t[1]);
        b.setMargin(new java.awt.Insets(2, 3, 2, 3));
        flat(b);
        if (t[2] instanceof javax.swing.JPopupMenu) {
          final javax.swing.JPopupMenu menu = (javax.swing.JPopupMenu) t[2];
          b.addActionListener(e -> menu.show(b, 0, b.getHeight()));
        } else {
          final Runnable run = (Runnable) t[2];
          b.addActionListener(e -> run.run());
        }
        fmtButtons.add(b);
        bar.add(b);
      }
      areaLabel.setToolTipText("Saved when you leave the box");
      fmtBar = bar;
      folderBtn.addActionListener(e -> openFolder());
      simBtn.addActionListener(e -> openSelected());
      copyBtn.addActionListener(e -> copyLinks());
      folderBtn.setText("Folder");
      copyBtn.setText("Copy path");
      folderBtn.setToolTipText("Open the run folder");
      copyBtn.setToolTipText("Copy the run number and the path of its file (Ctrl+C)");
      simBtn.setToolTipText("STAR-CCM+'s Load Simulation dialog with the latest file of this run filled in (processes, parallel, "
          + "power...). Already open: its tab comes to the front. (Enter)");
      for (JButton b : new JButton[] {folderBtn, copyBtn, hideBtn}) { flat(b); b.setFocusable(true); }
      simBtn.setFont(simBtn.getFont().deriveFont(Font.BOLD));
      simBtn.setForeground(java.awt.Color.WHITE);
      simBtn.setBackground(new java.awt.Color(0x1F, 0x5F, 0xAF));
      simBtn.setOpaque(true);
      simBtn.setBorderPainted(false);
      simBtn.setFocusPainted(false);
      simBtn.setMargin(new java.awt.Insets(4, 12, 4, 12));
      hideBtn.addActionListener(e -> hideOrShow());
      hideBtn.setText("Hide");
      headline.setFont(headline.getFont().deriveFont(Font.BOLD));
      areaLabel.setForeground(grey);

      JButton change = new JButton("Change...");
      change.setToolTipText("Show the runs of another project");
      change.addActionListener(e -> changeFolder());

      w = new JDialog(Ui.owner(), "Tracker", java.awt.Dialog.ModalityType.MODELESS);
      w.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
      JButton close = new JButton("Close");
      close.addActionListener(e -> w.dispose());

      JPanel topLeft = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0));
      final JLabel casesIn = new JLabel("Project");
      casesIn.setForeground(grey);
      folderName.setFont(folderName.getFont().deriveFont(Font.BOLD));
      // The List view shows the table, the Tree view shows the runs as a family tree.
      final javax.swing.JToggleButton listB = new javax.swing.JToggleButton("List"), treeB = new javax.swing.JToggleButton("Tree", treeIcon());
      javax.swing.ButtonGroup lt = new javax.swing.ButtonGroup();
      lt.add(listB);
      lt.add(treeB);
      for (javax.swing.JToggleButton b : new javax.swing.JToggleButton[] {listB, treeB}) {
        b.setFocusable(false);
        b.setMargin(new java.awt.Insets(2, 8, 2, 8));
      }
      listB.setToolTipText("Runs as a list");
      treeB.setToolTipText("Runs as a family tree (click: select, double-click: open, drag: move the view)");
      listB.addActionListener(e -> showView("list"));
      treeB.addActionListener(e -> showView("tree"));
      viewButtons = new javax.swing.JToggleButton[] {listB, treeB};
      topLeft.add(listB);
      topLeft.add(treeB);
      groupBox.setFocusable(false);
      groupBox.setToolTipText("Untick to list all runs in run order; the tooltip of a run shows its file and folder");
      groupBox.addActionListener(e -> { Env.setPref("trackerFlat", groupBox.isSelected() ? "" : "1"); rebuild(); });
      topLeft.add(groupBox);
      topLeft.add(javax.swing.Box.createHorizontalStrut(10));
      topLeft.add(casesIn);
      topLeft.add(folderName);
      topLeft.add(change);
      topLeft.add(javax.swing.Box.createHorizontalStrut(16));
      topLeft.add(filter);
      clearFilter.setToolTipText("Clear the filters (Esc in the filter field)");
      clearFilter.addActionListener(e -> { filter.setText(""); statusFilter.setSelectedIndex(0); rebuild(); });
      clearFilter.setVisible(false);
      topLeft.add(clearFilter);
      topLeft.add(statusFilter);
      topLeft.add(showHidden);
      summary.setForeground(grey);
      JPanel topRight = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 10, 0));
      topRight.add(summary);

      JPanel top = new JPanel(new BorderLayout());
      top.add(topLeft, BorderLayout.WEST);
      top.add(topRight, BorderLayout.EAST);

      details = new JPanel(new BorderLayout(10, 6));
      details.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 2));
      JPanel acts = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 2, 0));
      acts.add(simBtn);
      acts.add(javax.swing.Box.createHorizontalStrut(6));
      for (JButton b : new JButton[] {folderBtn, copyBtn, hideBtn}) acts.add(b);
      JPanel head = new JPanel();   // rows of different heights: headline, actions, status labels
      head.setLayout(new javax.swing.BoxLayout(head, javax.swing.BoxLayout.Y_AXIS));
      for (javax.swing.JComponent c : new javax.swing.JComponent[] {headline, acts, chips}) {
        c.setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
        if (c != headline) head.add(javax.swing.Box.createVerticalStrut(6));
        head.add(c);
      }
      details.add(head, BorderLayout.NORTH);
      JPanel areaBox = new JPanel(new BorderLayout(0, 2));
      JPanel areaHead = new JPanel(new BorderLayout(0, 2));
      areaHead.add(areaLabel, BorderLayout.NORTH);
      areaHead.add(fmtBar, BorderLayout.SOUTH);
      areaBox.add(areaHead, BorderLayout.NORTH);
      areaBox.add(new JScrollPane(live), BorderLayout.CENTER);
      details.add(areaBox, BorderLayout.CENTER);
      details.setMinimumSize(new java.awt.Dimension(360, 160));

      JPanel bottom = new JPanel(new BorderLayout());
      JPanel btns = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
      btns.add(close);
      JPanel msgRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0));
      msgRow.add(message);
      msgRow.add(undoBtn);
      bottom.add(msgRow, BorderLayout.CENTER);
      bottom.add(btns, BorderLayout.EAST);

      JPanel root = new JPanel(new BorderLayout(0, 8));
      root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
      root.add(top, BorderLayout.NORTH);
      tableScroll = new JScrollPane(table);
      tableScroll.getViewport().setBackground(java.awt.Color.WHITE);
      tableScroll.setMinimumSize(new java.awt.Dimension(400, 120));
      runTree = new RunTree();
      runTree.source = () -> {
        List<String[]> l = new ArrayList<>();
        for (String[] r : rows) if (showHidden.isSelected() || !hidden(r)) l.add(r);
        return l;
      };
      runTree.lineage = () -> rows;
      runTree.isHidden = id -> { String[] r = byId(id); return r != null && hidden(r); };
      runTree.isDimmed = id -> { String[] r = byId(id); return r != null && filtering() && !matches(r); };
      runTree.isStarred = this::pinned;
      runTree.shown = this::shown;
      runTree.openId = openId;
      for (final String k : new String[] {"UP", "DOWN", "LEFT", "RIGHT"}) {
        keyOn(runTree, k, () -> {
          String n = runTree.neighbour(runTree.picked, k);
          if (n == null) return;
          runTree.picked = n;
          selectQuiet(n);
          runTree.repaint();
          runTree.scrollToPicked();
        });
      }
      keyOn(runTree, "ENTER", () -> { if (runTree.picked != null) openSelected(); });
      keyOn(runTree, "SPACE", () -> { if (runTree.picked != null) { togglePin(runTree.picked); runTree.repaint(); } });
      keyOn(runTree, "DELETE", this::hideOrShow);
      keyOn(runTree, "CONTEXT_MENU", () -> {
        java.awt.Rectangle b = runTree.shownBox(runTree.picked);
        if (b != null) showMenu(runTree, b.x + b.width / 2, b.y + b.height / 2, true);
      });
      runTree.onClick = (id, n) -> {
        selectQuiet(id);
        if (n == 2) openSelected();
      };
      runTree.onMenu = (id, e) -> {
        selectQuiet(id);
        showMenu(runTree, e.getX(), e.getY(), true);
      };
      JScrollPane treeScroll = new JScrollPane(runTree);
      treeScroll.getViewport().setBackground(java.awt.Color.WHITE);
      treeScroll.getVerticalScrollBar().setUnitIncrement(16);
      treeScroll.getHorizontalScrollBar().setUnitIncrement(16);
      final JButton zoomPct = Ui.link("100 %");
      zoomPct.setToolTipText("The mouse wheel zooms. Click: back to 100 % (Ctrl+1)");
      zoomPct.addActionListener(e -> runTree.setZoom(1.0, null));
      final JButton fitBtn = new JButton("Fit to view");
      fitBtn.setToolTipText("Show the whole tree, at least at 50 % (Ctrl+0)");
      fitBtn.setFocusable(false);
      fitBtn.addActionListener(e -> runTree.fit());
      runTree.onZoom = () -> zoomPct.setText(Math.round(runTree.zoom * 100) + " %");
      JPanel zoomBar = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 2));
      zoomBar.add(zoomPct);
      zoomBar.add(javax.swing.Box.createHorizontalStrut(6));
      zoomBar.add(fitBtn);
      JPanel treeCard = new JPanel(new BorderLayout());
      treeCard.add(zoomBar, BorderLayout.NORTH);
      treeCard.add(treeScroll, BorderLayout.CENTER);
      treeCard.getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(javax.swing.KeyStroke.getKeyStroke("ctrl 0"), "simkitFit");
      treeCard.getActionMap().put("simkitFit", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { if (treeCard.isShowing()) runTree.fit(); }
      });
      treeCard.getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(javax.swing.KeyStroke.getKeyStroke("ctrl 1"), "simkitZoom1");
      treeCard.getActionMap().put("simkitZoom1", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { if (treeCard.isShowing()) runTree.setZoom(1.0, null); }
      });
      leftCards.add(tableScroll, "list");
      leftCards.add(treeCard, "tree");
      split = new javax.swing.JSplitPane(javax.swing.JSplitPane.HORIZONTAL_SPLIT, leftCards, details);
      split.setBorder(null);
      split.setDividerSize(7);
      split.setContinuousLayout(true);
      layoutDetails();
      root.add(split, BorderLayout.CENTER);
      root.add(bottom, BorderLayout.SOUTH);
      w.setContentPane(root);

      w.addWindowFocusListener(new java.awt.event.WindowAdapter() {
        @Override public void windowGainedFocus(java.awt.event.WindowEvent e) {
          if (!table.isEditing() && !editing) reload();
        }
      });
      // Ctrl+F anywhere in the window focuses the filter, Esc in the filter clears it.
      w.getRootPane().getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(javax.swing.KeyStroke.getKeyStroke("ctrl F"), "simkitFilter");
      w.getRootPane().getActionMap().put("simkitFilter", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { filter.requestFocusInWindow(); filter.selectAll(); }
      });
      keyOn(filter, "ESCAPE", () -> { filter.setText(""); table.requestFocusInWindow(); });
      reload();
      if (openId != null) jumpTo(openId);
      showView("tree".equals(Env.pref("trackerView")) ? "tree" : "list");
      w.pack();
      layoutDetails();
    }

    /** Details panel right of the table. The comment box takes the full height. */
    void layoutDetails() {
      if (split == null) return;
      split.setResizeWeight(0.6);
      tableScroll.setPreferredSize(new java.awt.Dimension(860, 560));
      details.setPreferredSize(new java.awt.Dimension(500, 560));
      split.resetToPreferredSizes();
      split.revalidate();
    }

    /** Focused row of the table, or null. */
    Item current() {
      int r = table.getSelectionModel().getLeadSelectionIndex();
      return r >= 0 && r < view.size() ? view.get(r) : null;
    }

    /** Folds or unfolds a sub-folder from the keyboard and keeps its heading selected. */
    void toggleKeep(String folder) {
      toggle(folder);
      for (int i = 0; i < view.size(); i++) if (view.get(i).isFolder() && view.get(i).folder.equals(folder)) table.setRowSelectionInterval(i, i);
    }

    void keyOn(javax.swing.JComponent c, String keyStroke, Runnable r) {
      c.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(javax.swing.KeyStroke.getKeyStroke(keyStroke), "simkit " + keyStroke);
      c.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke(keyStroke), "simkit " + keyStroke);
      c.getActionMap().put("simkit " + keyStroke, new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { r.run(); }
      });
    }

    /** Flat button with a border only on mouse-over. */
    void flat(final JButton b) {
      b.setFocusable(false);
      b.setContentAreaFilled(false);
      b.setBorderPainted(false);
      b.setFocusPainted(false);
      b.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mouseEntered(java.awt.event.MouseEvent e) { if (b.isEnabled()) { b.setContentAreaFilled(true); b.setBorderPainted(true); } }
        @Override public void mouseExited(java.awt.event.MouseEvent e) { b.setContentAreaFilled(false); b.setBorderPainted(false); }
      });
    }

    // ----- data -----

    void reload() {
      rows = trackerRows(dir);
      byCase.clear();
      ids.clear();
      for (String[] r : rows) byCase.computeIfAbsent(caseOf(r[COL_ID]), k -> new ArrayList<>()).add(r);
      for (String cid : byCase.keySet()) ids.put(cid, identityOf(dir, cid));
      w.setTitle("Tracker  -  project " + dir.getFileName() + "  -  " + dir);
      folderName.setText(dir.getFileName() == null ? dir.toString() : dir.getFileName().toString());
      folderName.setToolTipText(dir.toString());
      rebuild();
    }

    String description(String caseId) {
      List<String[]> v = byCase.get(caseId);
      return v == null || v.isEmpty() ? "" : v.get(0)[COL_DESC];
    }

    boolean hidden(String[] r) { return isHidden(ids.getOrDefault(caseOf(r[COL_ID]), new HashMap<>()), verOf(r[COL_ID])); }

    String[] byId(String id) {
      for (String[] r : rows) if (r[COL_ID].equals(id)) return r;
      return null;
    }

    boolean filtering() { return !filter.getText().trim().isEmpty() || statusFilter.getSelectedIndex() > 0; }

    /** True when the run passes the status filter and the text filter (run number, name, comment, status, based on). */
    boolean matches(String[] r) {
      if (!statusOk(r[COL_STATUS])) return false;
      String t = filter.getText().trim().toLowerCase(Locale.ROOT);
      if (t.isEmpty()) return true;
      String all = (shown(r[COL_ID]) + " " + nameOf(r[COL_FILE]) + " " + r[COL_COMMENT] + " " + r[COL_STATUS] + " "
          + (r[COL_BASED].isEmpty() ? "" : shown(r[COL_BASED]))).toLowerCase(Locale.ROOT);
      return all.contains(t);
    }

    boolean statusOk(String s) {
      switch (statusFilter.getSelectedIndex()) {
        case 1: return s.equals("planned") || s.equals("meshing") || s.equals("running");
        case 2: return s.equals("diverged");
        case 3: return s.equals("done") || s.equals("reported");
        case 4: return s.equals("dropped");
        case 5: return s.isEmpty();
        default: return true;
      }
    }

    /** Rebuilds the visible rows from the data, the filter and the folded sub-folders. Keeps the selection. */
    void rebuild() {
      if (table.isEditing()) table.getCellEditor().cancelCellEditing();
      Set<String> sel = new HashSet<>();
      for (int i : table.getSelectedRows()) if (i < view.size()) sel.add(view.get(i).key());
      String t = filter.getText().trim().toLowerCase(Locale.ROOT);
      view.clear();
      int nVers = 0, nRunning = 0, nHidden = 0, nShown = 0;
      for (Map.Entry<String, List<String[]>> e : byCase.entrySet()) {   // one entry: the project
        String cid = e.getKey();
        List<String[]> vis = new ArrayList<>();
        for (String[] r : e.getValue()) {
          boolean h = hidden(r);
          if (h) nHidden++;
          else { nVers++; if (r[COL_STATUS].equals("running") || r[COL_STATUS].equals("meshing")) nRunning++; }
          if (h && !showHidden.isSelected()) continue;
          if (!matches(r)) continue;
          vis.add(r);
        }
        if (vis.isEmpty()) continue;
        {   // pinned runs first, both groups in run order
          List<String[]> top = new ArrayList<>(), rest = new ArrayList<>();
          for (String[] r : vis) (pinned(r[COL_ID]) ? top : rest).add(r);
          vis = top;
          vis.addAll(rest);
        }
        folderRuns.clear();
        folderById.clear();
        for (String[] r : e.getValue()) {
          String fo = folderOf(r);
          folderById.put(r[COL_ID], fo);
          if (!hidden(r)) folderRuns.merge(fo, 1, Integer::sum);
        }
        nShown += vis.size();
        if (!groupBox.isSelected()) {   // flat: starred runs first, each part in the order of the sorted column
          List<String[]> top = new ArrayList<>(), rest = new ArrayList<>();
          for (String[] r : vis) (pinned(r[COL_ID]) ? top : rest).add(r);
          java.util.Comparator<String[]> cmp = java.util.Comparator.comparing(this::sortKey);
          if (!sortUp) cmp = cmp.reversed();
          top.sort(cmp);
          rest.sort(cmp);
          for (String[] r : top) view.add(new Item(cid, r));
          for (String[] r : rest) view.add(new Item(cid, r));
          continue;
        }
        Map<String, List<String[]>> byFolder = new TreeMap<>();   // "" (the project folder) first, without a heading
        for (String[] r : vis) byFolder.computeIfAbsent(folderById.get(r[COL_ID]), k -> new ArrayList<>()).add(r);
        for (Map.Entry<String, List<String[]>> f : byFolder.entrySet()) {
          if (!f.getKey().isEmpty()) view.add(new Item(cid, null, f.getKey()));
          if (f.getKey().isEmpty() || !folded.contains(f.getKey()) || filtering()) for (String[] r : f.getValue()) view.add(new Item(cid, r));
        }
      }
      model.fireTableDataChanged();
      rowHeights();
      for (int i = 0; i < view.size(); i++) if (sel.contains(view.get(i).key())) table.addRowSelectionInterval(i, i);
      boolean anyFolder = false;
      for (String fo : folderRuns.keySet()) anyFolder |= !fo.isEmpty();
      groupBox.setVisible(anyFolder && "list".equals(leftView));
      boolean flatNow = !groupBox.isSelected(), shownCol = table.getColumnModel().getColumnCount() > T_FOLDER;
      if (flatNow && !shownCol) table.addColumn(folderCol);
      if (!flatNow && shownCol) table.removeColumn(folderCol);
      for (int i = 0; i < table.getColumnModel().getColumnCount(); i++) {   // titles with the sort arrow of the flat list
        javax.swing.table.TableColumn tc = table.getColumnModel().getColumn(i);
        tc.setHeaderValue(model.getColumnName(tc.getModelIndex()));
      }
      table.getTableHeader().repaint();
      if (runTree != null && "tree".equals(leftView)) runTree.relayout();
      summary.setText((filtering() ? nShown + " of " + nVers + " runs" : plural(nVers, "run", "runs"))
          + (nRunning > 0 ? "  ·  " + nRunning + " meshing or running" : ""));
      clearFilter.setVisible(filtering());
      if (nHidden == 0 && showHidden.isSelected()) showHidden.setSelected(false);
      showHidden.setText("Show hidden (" + nHidden + ")");
      showHidden.setVisible(nHidden > 0);
      showDetails();
    }

    /** Sort key of a run for the flat list, by the sorted column. */
    String sortKey(String[] r) {
      switch (sortCol) {
        case T_STATUS: return r[COL_STATUS].isEmpty() ? "~" : r[COL_STATUS];
        case T_COMMENT: return Md.plain(r[COL_COMMENT]).toLowerCase(Locale.ROOT);
        case T_BASED: return r[COL_BASED].isEmpty() ? "" : String.format(Locale.ROOT, "%06d", runOf(r[COL_BASED]));
        case T_SAVED: return r[COL_SAVED];
        case T_FOLDER: return folderById.getOrDefault(r[COL_ID], "");
        default: return String.format(Locale.ROOT, "%06d", runOf(r[COL_ID]));
      }
    }

    void toggle(String folder) {
      if (filtering()) { say("Clear the filter to fold or unfold", grey); return; }
      if (!folded.remove(folder)) folded.add(folder);
      rebuild();
    }

    /** Sub-folder of a run relative to the project, "/" separated; "" when the run folder is in the project folder. */
    String folderOf(String[] r) {
      try {
        Path p = studyRunFolder(r).toAbsolutePath().normalize().getParent();
        Path root = dir.toAbsolutePath().normalize();
        if (p == null || !p.startsWith(root)) return "";
        return root.relativize(p).toString().replace('\\', '/');
      } catch (Throwable t) {
        return "";
      }
    }

    // ----- Family tree (each run under the run it is based on) -----

    /** Tree view icon, three linked boxes. */
    javax.swing.Icon treeIcon() {
      return new javax.swing.Icon() {
        @Override public int getIconWidth() { return 18; }
        @Override public int getIconHeight() { return 16; }
        @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
          java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
          g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
          g.translate(x, y);
          g.setColor(new java.awt.Color(0x4A, 0x55, 0x63));
          g.setStroke(new java.awt.BasicStroke(1.3f));
          g.drawRoundRect(1, 6, 5, 4, 2, 2);
          g.drawRoundRect(12, 1, 5, 4, 2, 2);
          g.drawRoundRect(12, 11, 5, 4, 2, 2);
          g.draw(new java.awt.geom.CubicCurve2D.Double(6, 8, 9, 8, 9, 3, 12, 3));
          g.draw(new java.awt.geom.CubicCurve2D.Double(6, 8, 9, 8, 9, 13, 12, 13));
          g.dispose();
        }
      };
    }

    JDialog treeWin;
    RunTree runTree;
    final java.awt.CardLayout leftLayout = new java.awt.CardLayout();
    final JPanel leftCards = new JPanel(leftLayout);
    String leftView = "list";
    javax.swing.JToggleButton[] viewButtons;

    /** Shows the List or Tree view. The choice is stored per user. */
    void showView(String v) {
      leftView = v;
      if (runTree != null && v.equals("tree")) {
        runTree.relayout();
        Item it = current();
        runTree.picked = it == null || it.isFolder() ? null : it.r[COL_ID];
        runTree.repaint();
        javax.swing.SwingUtilities.invokeLater(runTree::scrollToPicked);
      }
      leftLayout.show(leftCards, v);
      boolean anyFolder = false;
      for (String fo : folderRuns.keySet()) anyFolder |= !fo.isEmpty();
      groupBox.setVisible(anyFolder && v.equals("list"));
      if (viewButtons != null) viewButtons[v.equals("tree") ? 1 : 0].setSelected(true);
      Env.setPref("trackerView", v);
    }

    /** Selects the row of id. The filter changes only when the row is not visible. */
    void selectQuiet(String id) {
      for (int i = 0; i < view.size(); i++) {
        if (id.equals(view.get(i).key())) {
          table.setRowSelectionInterval(i, i);
          return;
        }
      }
      jumpTo(id);
    }

    void showTree() {
      if (treeWin != null && treeWin.isDisplayable()) {
        treeWin.toFront();
        return;
      }
      final RunTree ft = new RunTree();
      ft.source = () -> {
        List<String[]> l = new ArrayList<>();
        for (String[] r : rows) if (showHidden.isSelected() || !hidden(r)) l.add(r);
        return l;
      };
      ft.lineage = () -> rows;
      ft.isHidden = id -> { String[] r = byId(id); return r != null && hidden(r); };
      ft.shown = this::shown;
      ft.openId = openId;
      ft.onClick = (id, n) -> {
        jumpTo(id);
        if (n == 2) openSelected();
      };
      treeWin = new JDialog(w, "Family tree  -  " + dir.getFileName(), java.awt.Dialog.ModalityType.MODELESS);
      treeWin.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
      JScrollPane sp = new JScrollPane(ft);
      sp.getViewport().setBackground(java.awt.Color.WHITE);
      sp.setBorder(BorderFactory.createEmptyBorder());
      sp.getVerticalScrollBar().setUnitIncrement(16);
      sp.getHorizontalScrollBar().setUnitIncrement(16);
      JLabel hint = new JLabel("Click: select  \u00B7  double-click: open in STAR-CCM+");
      hint.setForeground(grey);
      hint.setBorder(BorderFactory.createEmptyBorder(6, 12, 8, 12));
      JPanel root = new JPanel(new BorderLayout());
      root.setBackground(java.awt.Color.WHITE);
      root.add(sp, BorderLayout.CENTER);
      root.add(hint, BorderLayout.SOUTH);
      treeWin.setContentPane(root);
      treeWin.addWindowFocusListener(new java.awt.event.WindowAdapter() {
        @Override public void windowGainedFocus(java.awt.event.WindowEvent e) { ft.relayout(); }   // picks up edits made in the tracker
      });
      ft.relayout();
      java.awt.Dimension d = ft.getPreferredSize();
      sp.setPreferredSize(new java.awt.Dimension(Math.min(1250, d.width + 20), Math.min(720, d.height + 20)));
      treeWin.pack();
      treeWin.setLocationRelativeTo(w);
      Env.track(treeWin);
      treeWin.setVisible(true);
    }

    void jumpTo(String id) {
      String[] r = byId(id);
      if (r == null) return;
      if (hidden(r)) showHidden.setSelected(true);
      folded.remove(folderOf(r));
      boolean cleared = filtering() && !matches(r);
      if (cleared) { filter.setText(""); statusFilter.setSelectedIndex(0); }
      rebuild();
      if (cleared) say("Filter cleared to show " + shown(id), grey);
      for (int i = 0; i < view.size(); i++) {
        if (id.equals(view.get(i).key())) {
          table.setRowSelectionInterval(i, i);
          table.scrollRectToVisible(table.getCellRect(i, 0, true));
          return;
        }
      }
    }

    // ----- Saving (each edit is written at once, one key at a time) -----

    void saveVersion(String[] r, int col, String key, String value) {
      if (value.equals(r[col])) return;
      try {
        setIdentityKey(dir, caseOf(r[COL_ID]), key + "_v" + verOf(r[COL_ID]), value);
        r[col] = value;
        if (col == COL_COMMENT && r[COL_ID].equals(areaKey) && !value.equals(liveMd())) setLive(value);   // otherwise the box would restore the old text
        afterSave("Saved: " + key + " of " + shown(r[COL_ID]));
      } catch (Throwable t) {
        say("NOT saved (" + key + " of " + shown(r[COL_ID]) + "): " + reason(t), red);
      }
    }

    void saveDescription(String caseId, String value) {
      if (value.equals(description(caseId))) return;
      try {
        setIdentityKey(dir, caseId, "description", value);
        for (String[] r : byCase.get(caseId)) r[COL_DESC] = value;
        if (("case:" + caseId).equals(areaKey) && !value.equals(liveMd())) setLive(value);
        afterSave("Saved: description of project " + caseId);
      } catch (Throwable t) {
        say("NOT saved (description of project " + caseId + "): " + reason(t), red);
      }
    }

    void afterSave(String what) {
      log.line("tracker: " + Character.toLowerCase(what.charAt(0)) + what.substring(1));
      say(what, green);
    }

    void say(String s, java.awt.Color c) {
      message.setForeground(c);
      message.setText(s);
      undoAction = null;
      undoBtn.setVisible(false);
    }

    // ----- Selection details -----

    List<Item> selected() {
      List<Item> out = new ArrayList<>();
      for (int i : table.getSelectedRows()) if (i < view.size()) out.add(view.get(i));
      return out;
    }

    void showDetails() {
      flushArea();   // a comment being typed is saved before the details change
      List<Item> sel = selected();
      List<Item> hs = hideable(sel);
      boolean unhide = unhideMode(hs);
      hideBtn.setIcon(actionIcon(unhide ? 5 : 4));
      hideBtn.setText(unhide ? "Unhide" : "Hide");
      hideBtn.setToolTipText(hs.isEmpty() ? "Select runs to hide"
          : unhide ? "Show again in the tracker" : "Hide from the tracker (the files are not changed; Hidden shows them again)");
      hideBtn.setEnabled(!hs.isEmpty());
      folderBtn.setEnabled(!sel.isEmpty());
      copyBtn.setEnabled(!sel.isEmpty());
      boolean oneRun = sel.size() == 1 && !sel.get(0).isFolder();
      simBtn.setEnabled(oneRun && !opening);
      simBtn.setToolTipText(oneRun ? "STAR-CCM+'s Load Simulation dialog with the latest file of this run filled in. Already open: its "
          + "tab comes to the front. (Enter)" : "Select a run");
      showChips(sel);
      String key = null, text = "";
      if (sel.isEmpty() && !byCase.isEmpty()) {   // the project: name, run count and its description
        String cid = byCase.keySet().iterator().next();
        Map<String, String> id = ids.getOrDefault(cid, new HashMap<>());
        List<String> bits = new ArrayList<>();
        bits.add(plural(byCase.get(cid).size(), "run", "runs"));
        if (!id.getOrDefault("parent_case", "").isEmpty()) bits.add("from project " + id.get("parent_case"));
        headline.setText("<html>Project " + html(cid) + "<br><font color='#6B7580'>" + html(String.join("  ·  ", bits))
            + "  ·  select a run to see its details</font></html>");
        areaLabel.setText("Description");
        key = "case:" + cid;
        text = description(cid);
      } else if (sel.isEmpty()) {
        headline.setText("No runs in this project");
        areaLabel.setText("Description");
      } else if (sel.size() > 1) {
        headline.setText("<html>" + sel.size() + " rows selected&nbsp;&nbsp;<font color='#6B7580'>right-click: set their status, "
            + "copy their references</font></html>");
        areaLabel.setText("Comments");
      } else if (sel.get(0).isFolder()) {   // a sub-folder heading
        Item it = sel.get(0);
        headline.setText("<html>" + html(it.folder) + "<br><font color='#6B7580'>" + plural(folderRuns.getOrDefault(it.folder, 0), "run", "runs")
            + "  ·  sub-folder of the project</font></html>");
        areaLabel.setText("Comments");
      } else {
        String[] r = sel.get(0).r;
        Map<String, String> id = ids.getOrDefault(sel.get(0).caseId, new HashMap<>());
        List<String> bits = new ArrayList<>();
        bits.add("file " + r[COL_FILE]);
        bits.add(r[COL_BASED].isEmpty() ? "first run" : "based on " + shown(r[COL_BASED]));
        bits.add("saved " + r[COL_SAVED]);
        if (!id.getOrDefault("mesh_level", "").isEmpty()) bits.add("mesh: " + id.get("mesh_level")
            + (id.getOrDefault("mesh_cells", "").isEmpty() ? "" : ", " + id.get("mesh_cells") + " cells"));
        if (r[COL_ID].equals(openId)) bits.add("open in STAR-CCM+");
        if (hidden(r)) bits.add("hidden");
        headline.setText("<html>" + html(shown(r[COL_ID])) + (!nameOf(r[COL_FILE]).isEmpty() ? "&nbsp;&nbsp;" + html(nameOf(r[COL_FILE])) : "")
            + "<br><font color='#6B7580'>" + html(String.join("  ·  ", bits))
            + "</font></html>");
        areaLabel.setText("Comments");
        key = r[COL_ID];
        text = r[COL_COMMENT];
      }
      if (key == null || !key.equals(areaKey) || !editing) {   // never overwrite what is being typed
        if (editing && (key == null || !key.equals(areaKey))) editing = false;
        areaKey = key;
        if (!text.equals(liveMd())) setLive(text);
        live.setEditable(key != null);
        live.setBackground(key != null ? java.awt.Color.WHITE : new java.awt.Color(0xF4, 0xF5, 0xF7));
        hint = key == null ? "" : key.startsWith("case:") ? "Description of the project" : "Comment";
        live.repaint();
      }
      for (JButton b : fmtButtons) b.setEnabled(key != null);
    }

    /** Status labels under the headline. A click sets that status on the selection, for a folder heading on all its runs. */
    void showChips(List<Item> sel) {
      chips.removeAll();
      if (!sel.isEmpty()) {
        boolean one = sel.size() == 1 && !sel.get(0).isFolder();
        String cur = one ? sel.get(0).r[COL_STATUS] : null;
        int n = statusTargets().size();
        JLabel lab = new JLabel(one ? "Status" : "Status of the " + plural(n, "run", "runs"));
        lab.setForeground(grey);
        chips.add(lab);
        List<String> labels = new ArrayList<>(Arrays.asList(STATUSES));
        labels.remove("");
        labels.add("no status");
        for (final String lb : labels) {
          final String st = lb.equals("no status") ? "" : lb;
          final boolean on = cur != null && st.equals(cur);
          final java.awt.Color[] c = st.isEmpty() ? new java.awt.Color[] {new java.awt.Color(0xEC, 0xEF, 0xF3), grey} : statusColors(st);
          JLabel chip = new JLabel(st) {
            private static final long serialVersionUID = 1L;
            @Override protected void paintComponent(java.awt.Graphics g0) {
              java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
              g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
              if (on) { g.setColor(c[0]); g.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, getHeight(), getHeight()); }
              else { g.setColor(new java.awt.Color(0xD5, 0xD9, 0xDE)); g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, getHeight(), getHeight()); }
              g.dispose();
              super.paintComponent(g0);
            }
          };
          chip.setForeground(on ? c[1] : grey);
          chip.setBorder(BorderFactory.createEmptyBorder(2, 9, 2, 9));
          chip.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
          chip.setText(lb);
          chip.setToolTipText(on ? "Current status" : one ? "Set the status to " + lb : "Set the status of the " + plural(n, "run", "runs") + " to " + lb);
          chip.setCursor(java.awt.Cursor.getPredefinedCursor(on ? java.awt.Cursor.DEFAULT_CURSOR : java.awt.Cursor.HAND_CURSOR));
          chip.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { if (!on) setStatusAll(st); }
          });
          chips.add(chip);
        }
      }
      chips.revalidate();
      chips.repaint();
    }

    String viewerCss() {
      Font f = table.getFont();
      return "body{font-family:'" + f.getFamily() + "';font-size:" + f.getSize() + "pt;margin:2px}p{margin-top:0;margin-bottom:5px}"
          + "ul,ol{margin-top:0;margin-bottom:5px;margin-left:20px;margin-left-ltr:22px}li{margin-bottom:1px}"
          + ".empty{color:#B8BEC6;font-style:italic}";   // margin-left-ltr is the Swing CSS property for the list indent
    }

    // ----- Comment box editing (leaving the box or Esc saves) -----

    void startEdit() {
      if (areaKey == null || selected().size() != 1) return;
      editing = true;
      if (!live.isFocusOwner()) {
        live.requestFocusInWindow();
        live.setCaretPosition(live.getDocument().getLength());
      }
    }

    void endEdit() {
      if (!editing) return;
      flushArea();
      editing = false;
      table.requestFocusInWindow();
    }

    /** Character attributes for a text run. All keys are set so that nothing is inherited from the surrounding text. */
    javax.swing.text.SimpleAttributeSet attrs(boolean b, boolean i, boolean u, String colour) {
      javax.swing.text.SimpleAttributeSet a = new javax.swing.text.SimpleAttributeSet();
      javax.swing.text.StyleConstants.setBold(a, b);
      javax.swing.text.StyleConstants.setItalic(a, i);
      javax.swing.text.StyleConstants.setUnderline(a, u);
      javax.swing.text.StyleConstants.setForeground(a, colour == null ? java.awt.Color.BLACK : java.awt.Color.decode(Md.COLORS.get(colour)));
      a.addAttribute(COLOUR, colour == null ? "" : colour);
      return a;
    }

    /** Inserts marked-up text (**bold** ...) at offset at, formatted and without the marks. Returns the inserted length. */
    int insertMd(int at, String md) throws javax.swing.text.BadLocationException {
      javax.swing.text.StyledDocument d = live.getStyledDocument();
      javax.swing.text.SimpleAttributeSet none = attrs(false, false, false, null);
      int p = at;
      String[] ls = md.split("\n", -1);
      for (int j = 0; j < ls.length; j++) {
        String l = ls[j];
        if (j > 0) { d.insertString(p, "\n", none); p++; }
        Matcher b = Md.BULLET.matcher(l), n = Md.NUMBER.matcher(l);
        String body = b.matches() ? b.group(1) : n.matches() ? n.group(2) : l;
        String pre = b.matches() ? l.substring(0, l.length() - l.replaceAll("^\\s+", "").length()) + "\u2022 "
            : l.substring(0, l.length() - body.length());
        d.insertString(p, pre, none);
        p += pre.length();
        for (Md.Run r : Md.runs(body)) {
          d.insertString(p, r.text, attrs(r.b, r.i, r.u, r.color));
          p += r.text.length();
        }
      }
      return p - at;
    }

    /** Shows a marked-up comment in the box. */
    void setLive(String md) {
      try {
        live.getDocument().remove(0, live.getDocument().getLength());
        insertMd(0, md);
      } catch (javax.swing.text.BadLocationException e) {
        live.setText(md);
      }
      liveLoaded = md;
      liveNorm = readLive();
      undo.discardAllEdits();
      live.setCaretPosition(0);
    }

    /** The box as text with marks: "- " for a bullet, **bold**, *italic*, __underline__, [red]...[/]. */
    String readLive() {
      javax.swing.text.StyledDocument d = live.getStyledDocument();
      String t = txt(live);
      List<String> out = new ArrayList<>();
      int at = 0;
      for (String l : t.split("\n", -1)) {
        Matcher b = Pattern.compile("^(\\s*)[\u2022*-]\\s+(.*)$").matcher(l), n = Md.NUMBER.matcher(l);
        String body = b.matches() ? b.group(2) : n.matches() ? n.group(2) : l;
        String pre = b.matches() ? b.group(1) + "- " : l.substring(0, l.length() - body.length());
        List<Md.Run> rs = new ArrayList<>();
        for (int k = at + l.length() - body.length(); k < at + l.length(); k++) {
          javax.swing.text.AttributeSet a = d.getCharacterElement(k).getAttributes();
          Object c = a.getAttribute(COLOUR);
          rs.add(new Md.Run(String.valueOf(t.charAt(k)), javax.swing.text.StyleConstants.isBold(a),
              javax.swing.text.StyleConstants.isItalic(a), javax.swing.text.StyleConstants.isUnderline(a),
              c instanceof String && Md.COLORS.containsKey(c) ? (String) c : null));
        }
        out.add(pre + Md.line(rs));
        at += l.length() + 1;
      }
      return String.join("\n", out);
    }

    /** Box content as marked-up text. Returns the original text when the box is unchanged since loading. */
    String liveMd() {
      String now = readLive();
      return now.equals(liveNorm) ? liveLoaded : now;
    }

    /** Toggles bold, italic or underline on the selection, or for the next typed text when nothing is selected. */
    void style(Object key) {
      int a = live.getSelectionStart(), b = live.getSelectionEnd();
      javax.swing.text.StyledDocument d = live.getStyledDocument();
      if (a == b) {
        javax.swing.text.MutableAttributeSet in = live.getInputAttributes();
        in.addAttribute(key, !Boolean.TRUE.equals(in.getAttribute(key)));
      } else {
        String t = txt(live);
        boolean all = true;
        for (int k = a; k < b; k++) {
          if (!Character.isWhitespace(t.charAt(k)) && !Boolean.TRUE.equals(d.getCharacterElement(k).getAttributes().getAttribute(key))) all = false;
        }
        javax.swing.text.SimpleAttributeSet s = new javax.swing.text.SimpleAttributeSet();
        s.addAttribute(key, !all);
        d.setCharacterAttributes(a, b - a, s, false);
      }
      live.requestFocusInWindow();
    }

    /** Sets a text colour (null removes it) on the selection, or for the next typed text. */
    void colour(String name) {
      javax.swing.text.SimpleAttributeSet s = new javax.swing.text.SimpleAttributeSet();
      javax.swing.text.StyleConstants.setForeground(s, name == null ? java.awt.Color.BLACK : java.awt.Color.decode(Md.COLORS.get(name)));
      s.addAttribute(COLOUR, name == null ? "" : name);
      int a = live.getSelectionStart(), b = live.getSelectionEnd();
      if (a == b) live.getInputAttributes().addAttributes(s);
      else live.getStyledDocument().setCharacterAttributes(a, b - a, s, false);
      live.requestFocusInWindow();
    }

    /** A space after "-" or "*" at the start of a line makes it a bullet, as in a word processor. */
    void space() {
      try {
        int caret = live.getCaretPosition(), ls = lineStart(live, caret);
        if (live.getSelectionStart() == live.getSelectionEnd() && live.getText(ls, caret - ls).matches("\\s*[-*]")) {
          live.getDocument().remove(caret - 1, 1);
          live.getDocument().insertString(caret - 1, "\u2022 ", attrs(false, false, false, null));
          return;
        }
      } catch (javax.swing.text.BadLocationException e) { /* an ordinary space */ }
      live.replaceSelection(" ");
    }

    /** Comment template: the per-user template, else config/comment_template.txt (same marks as a comment),
     *  else COMMENT_TEMPLATE. */
    String templateText() {
      String mine = Env.pref("trackerTemplate");
      if (mine != null && !mine.trim().isEmpty()) return mine;
      try {
        Path f = Fs.config("comment_template.txt");
        if (Files.isRegularFile(f)) {
          String t = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "").replaceAll("\\s+$", "");
          if (!t.trim().isEmpty()) return t;
        }
      } catch (Throwable x) { /* use COMMENT_TEMPLATE */ }
      return COMMENT_TEMPLATE;
    }

    /** Inserts the template and puts the caret on the first empty bullet, else at the end of its first line. */
    void template() {
      String t = templateText();
      String cur = txt(live);
      try {
        int at = 0;
        if (cur.trim().isEmpty()) {
          live.getDocument().remove(0, live.getDocument().getLength());
        } else {
          at = live.getDocument().getLength();
          String gap = cur.endsWith("\n") ? "\n" : "\n\n";
          live.getDocument().insertString(at, gap, attrs(false, false, false, null));
          at += gap.length();
        }
        int n = insertMd(at, t);
        String ins = txt(live).substring(at, at + n);
        Matcher m = Pattern.compile("(?m)^\\s*(?:\u2022|\\d+\\.)\\s*$").matcher(ins);
        int first = ins.indexOf('\n');
        live.setCaretPosition(at + (m.find() ? m.end() : first < 0 ? ins.length() : first));
      } catch (javax.swing.text.BadLocationException e) { /* the box changed meanwhile */ }
      live.requestFocusInWindow();
    }

    /** Stores the box content, with formatting, as the per-user template. */
    void saveTemplate() {
      String t = readLive().replaceAll("\\s+$", "");
      if (t.trim().isEmpty()) {
        say("Template: write it in the box first (headings, bullets...), then choose this again", red);
        return;
      }
      Env.setPref("trackerTemplate", t);
      say("Template saved: Template > Insert template now gives this text (for you only)", green);
    }

    /** The text as the document holds it ("\n" line ends; JTextPane.getText() gives "\r\n" on Windows). */
    String txt(javax.swing.text.JTextComponent e) {
      try {
        return e.getDocument().getText(0, e.getDocument().getLength());
      } catch (javax.swing.text.BadLocationException x) {
        return e.getText();
      }
    }

    int lineStart(javax.swing.text.JTextComponent e, int off) {
      javax.swing.text.Element root = e.getDocument().getDefaultRootElement();
      return root.getElement(root.getElementIndex(off)).getStartOffset();
    }

    int lineEnd(javax.swing.text.JTextComponent e, int off) {
      javax.swing.text.Element root = e.getDocument().getDefaultRootElement();
      return Math.min(e.getDocument().getLength(), root.getElement(root.getElementIndex(off)).getEndOffset());
    }

    void replaceRange(javax.swing.text.JTextComponent e, String text, int a, int b) throws javax.swing.text.BadLocationException {
      e.getDocument().remove(a, b - a);
      e.getDocument().insertString(a, text, null);
    }

    /** Formatting button. When the box is not in edit mode, a click first opens it for editing with the caret at the end. */
    void fmt(Runnable r) {
      if (!editing) startEdit();
      if (editing) r.run();
    }

    void bind(javax.swing.text.JTextComponent a, String keyStroke, Runnable r) {
      a.getInputMap().put(javax.swing.KeyStroke.getKeyStroke(keyStroke), keyStroke);
      a.getActionMap().put(keyStroke, new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { r.run(); }
      });
    }

    /** Turns the selected lines, or the current line, into a bullet or numbered list. On a list it reverts to plain lines. */
    void list(Boolean numbered) {
      javax.swing.text.JTextComponent area = live;
      try {
        int s0 = area.getSelectionStart(), s1 = area.getSelectionEnd();
        if (s1 > s0 && lineStart(area, s1) == s1) s1--;
        int start = lineStart(area, s0), end = lineEnd(area, s1);
        if (end > start && txt(area).charAt(end - 1) == '\n') end--;
        String[] ls = txt(area).substring(start, end).split("\n", -1);
        boolean all = true;
        if (numbered != null) for (String l : ls) if (!l.trim().isEmpty()) all &= (numbered ? Md.NUMBER : Md.BULLET).matcher(l).matches();
        int[] at = new int[ls.length];
        for (int i = 0, p = start; i < ls.length; p += ls[i].length() + 1, i++) at[i] = p;
        int n = 0;
        for (String l : ls) if (!l.trim().isEmpty() || ls.length == 1) n++;
        for (int i = ls.length - 1; i >= 0; i--) {   // bottom-up so that earlier offsets stay valid
          String l = ls[i];
          if (l.trim().isEmpty() && ls.length > 1) continue;
          Matcher b = Md.BULLET.matcher(l), k = Md.NUMBER.matcher(l);
          String body = b.matches() ? b.group(1) : k.matches() ? k.group(2) : l.replaceAll("^\\s+", "");
          area.getDocument().remove(at[i], l.length() - body.length());
          String pre = all ? "" : numbered ? (n--) + ". " : "\u2022 ";
          if (!all && !numbered) n--;
          area.getDocument().insertString(at[i], pre, attrs(false, false, false, null));
        }
        area.setCaretPosition(lineEnd(area, Math.min(area.getDocument().getLength(), start)) - (lineEnd(area, start) < area.getDocument().getLength() ? 1 : 0));
      } catch (javax.swing.text.BadLocationException e) { /* nothing selected */ }
      area.requestFocusInWindow();
    }

    /** Enter: in a list, the next line starts with the next bullet or number; Enter on an empty item ends the list. */
    void newLine() {
      javax.swing.text.JTextComponent area = live;
      try {
        int caret = area.getCaretPosition(), ls = lineStart(area, caret);
        String before = area.getText(ls, caret - ls);
        Matcher b = Pattern.compile("^(\\s*)([-*\u2022])\\s+(.*)$").matcher(before), k = Md.NUMBER.matcher(before);
        if (b.matches() || k.matches()) {
          String rest = b.matches() ? b.group(3) : k.group(2);
          if (rest.trim().isEmpty()) {   // empty item: end the list
            replaceRange(area, "", ls, caret);
            return;
          }
          area.replaceSelection("\n" + (b.matches() ? b.group(1) + b.group(2) + " " : (Integer.parseInt(k.group(1)) + 1) + ". "));
          return;
        }
      } catch (javax.swing.text.BadLocationException e) { /* plain new line */ }
      area.replaceSelection("\n");
    }

    /** Saves the box content (comment or description) if it differs from the stored text. Line breaks are kept. */
    void flushArea() {
      if (areaKey == null || !live.isEditable()) return;
      String now = readLive();
      String s = now.equals(liveNorm) ? liveLoaded : now.replace("\r", "").replaceAll("[ \\t]+\n", "\n").replaceAll("^\n+|\\s+$", "");
      liveLoaded = s;   // prevents a reload under the caret
      liveNorm = now;
      if (areaKey.startsWith("case:")) {
        String cid = areaKey.substring(5);
        if (!byCase.containsKey(cid) || s.equals(description(cid))) return;
        saveDescription(cid, s);
      } else {
        String[] r = byId(areaKey);
        if (r == null || s.equals(r[COL_COMMENT])) return;
        saveVersion(r, COL_COMMENT, "comment", s);
      }
      if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);   // keeps the selection
      if (!view.isEmpty()) rowHeights();
    }

    // ----- actions -----

    /** True when the click is on the pin star of a run row. The star is at 16 to 28 px in the icon, after a 24 px cell inset. */
    boolean onRunStar(int row, java.awt.event.MouseEvent e) {
      int x = e.getX() - table.getCellRect(row, T_ID, false).x;
      return x >= 38 && x <= 54;
    }

    /** Copies "ID  path" per selected row to the clipboard. The path is the latest .sim of a run, or the project folder. */
    void copyLinks() {
      List<String> lines = new ArrayList<>();
      for (Item it : selected()) {
        if (it.isFolder()) lines.add(it.folder + "  " + dir.resolve(it.folder).toAbsolutePath().normalize());
        else lines.add(shown(it.r[COL_ID]) + "  " + fileOf(dir, it.r).toAbsolutePath().normalize());
      }
      if (lines.isEmpty()) return;
      try {
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(
            String.join(System.lineSeparator(), lines)), null);
        say("Copied " + (lines.size() == 1 ? lines.get(0) : lines.size() + " references (ID and path)")
            + "  -  paste it in a mail or a document", green);
      } catch (Throwable t) {
        say("Cannot copy: " + reason(t), red);
      }
    }

    /** Run folder of a study run, else the folder of its latest file. */
    Path studyRunFolder(String[] r) {
      Path rec = runRecords(dir).get(runOf(r[COL_ID]));
      if (rec != null && rec.getFileName().toString().equals(RUN_TXT)) return rec.getParent();
      Path f = fileOf(dir, r);
      return f.getParent() == null ? dir : f.getParent();
    }

    /** Sets a status on every selected run. A folder heading applies it to all its runs. */
    /** Runs a status change acts on: the selected runs and the runs of selected folder headings. */
    List<String[]> statusTargets() {
      List<String[]> vs = new ArrayList<>();
      for (Item it : selected()) {
        if (it.isFolder()) { for (String[] r : byCase.get(it.caseId)) if (folderOf(r).equals(it.folder) && !vs.contains(r)) vs.add(r); }
        else if (!vs.contains(it.r)) vs.add(it.r);
      }
      return vs;
    }

    /** Sets a status on the selected runs (a folder heading: all its runs). A change of several runs offers Undo. */
    void setStatusAll(String status) {
      Map<String[], String> before = new LinkedHashMap<>();
      List<String> bad = writeStatus(statusTargets(), status, before);
      if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);
      String st = status.isEmpty() ? "no status" : "'" + status + "'";
      log.line("tracker: status " + st + " on " + before.size() + " run(s)");
      if (!bad.isEmpty()) say("NOT saved on " + String.join(", ", bad), red);
      else if (before.size() > 1) {
        sayUndo("Status " + st + " set on " + before.size() + " runs.", () -> {
          List<String> bad2 = new ArrayList<>();
          for (Map.Entry<String[], String> e : before.entrySet()) bad2.addAll(writeStatus(Collections.singletonList(e.getKey()), e.getValue(), new HashMap<>()));
          if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);
          say(bad2.isEmpty() ? "Status of " + before.size() + " runs restored." : "NOT restored on " + String.join(", ", bad2), bad2.isEmpty() ? green : red);
          showDetails();
        });
      } else say("Saved: status " + st + (before.isEmpty() ? " (unchanged)" : " on " + shown(before.keySet().iterator().next()[COL_ID])), green);
      showDetails();
    }

    /** Writes a status to run.txt of each run that differs. before gets each changed run with its old status. Returns
     *  the runs that could not be written. */
    List<String> writeStatus(List<String[]> vs, String status, Map<String[], String> before) {
      List<String> bad = new ArrayList<>();
      for (String[] r : vs) {
        if (r[COL_STATUS].equals(status)) continue;
        try {
          String old = r[COL_STATUS];
          setIdentityKey(dir, caseOf(r[COL_ID]), "status_v" + verOf(r[COL_ID]), status);
          r[COL_STATUS] = status;
          before.put(r, old);
        } catch (Throwable t) {
          bad.add(r[COL_ID]);
        }
      }
      return bad;
    }

    /** .sim file of the selected run, or of the latest run of a selected folder heading. */
    Path selectedSim() {
      List<Item> sel = selected();
      if (sel.size() != 1) return null;
      String[] r = sel.get(0).r;
      if (r == null) {   // a sub-folder heading: its latest run
        for (String[] x : byCase.getOrDefault(sel.get(0).caseId, Collections.emptyList())) if (folderOf(x).equals(sel.get(0).folder)) r = x;
        if (r == null) return null;
      }
      return fileOf(dir, r);
    }

    /** Opens the selected run in a STAR-CCM+ tab. If it is already open with a tab, that tab comes to the front.
     *  Otherwise the STAR-CCM+ Load Simulation dialog opens with the file filled in, with the process and host settings
     *  of File > Load. A copy loaded without a tab is closed first. Without the dialog, the path is copied for File > Load. */
    void openSelected() {
      final Path f = selectedSim();
      if (f == null || opening) return;
      if (!Files.isRegularFile(f)) { say("Not found: " + f + " (deleted? the tracker reloads when you come back to it)", red); return; }
      Object tab = simWindow(f);
      if (tab != null) {
        try {
          tab.getClass().getMethod("setActive", boolean.class).invoke(tab, true);
          say(f.getFileName() + " is already open: its tab is now in front", green);
        } catch (Throwable t) {
          say(f.getFileName() + " is already open in STAR-CCM+: pick its tab", green);
        }
        return;
      }
      if (isOpen(f)) {   // loaded without a tab: close that copy, then load with a tab
        opening = true;
        simBtn.setEnabled(false);
        say("Closing a copy of " + f.getFileName() + " that was loaded without a tab ...", grey);
        Thread t = new Thread(() -> {
          String err = null;
          for (Simulation s : new ArrayList<>(SimulationManager.getSingleton().simulations())) {
            try {
              String p = s.getSessionPath();
              if (p != null && Fs.same(Paths.get(p), f)) s.close(star.base.neo.ServerConnection.CloseOption.ForceClose);
            } catch (Throwable x) {
              err = reason(x);
            }
          }
          final String e2 = err;
          javax.swing.SwingUtilities.invokeLater(() -> {
            opening = false;
            showDetails();
            if (e2 != null && isOpen(f)) say("Could not close the copy without a tab (" + e2 + "): close STAR-CCM+ and open again", red);
            else showLoadDialog(f);
          });
        }, "SimKit close hidden sim");
        t.setDaemon(true);
        t.start();
        return;
      }
      showLoadDialog(f);
    }

    void showLoadDialog(Path f) {
      try {
        say("Load Simulation: " + f.getFileName() + " filled in; choose the processes and options, then OK", grey);
        loadDialog(f, true);
        log.line("tracker: Load Simulation dialog for " + f);
      } catch (Throwable t) {
        try {
          java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(f.toString()), null);
        } catch (Throwable x) { /* nothing to copy into */ }
        say("STAR-CCM+'s Load dialog could not be shown (" + reason(t) + "). Use File > Load: the path is copied, paste it there", red);
      }
    }

    void openFolder() {
      List<Item> sel = selected();
      if (sel.isEmpty()) return;
      Path fd = sel.get(0).isFolder() ? dir.resolve(sel.get(0).folder) : studyRunFolder(sel.get(0).r);
      try { Ui.browse(fd.toUri().toString()); } catch (Throwable t) { say("Cannot open: " + reason(t), red); }
    }

    /** Items Hide acts on. The project row is excluded. */
    List<Item> hideable(List<Item> sel) {
      List<Item> out = new ArrayList<>();
      for (Item it : sel) if (!it.isFolder()) out.add(it);
      return out;
    }

    /** True when every item is hidden, so the button unhides. */
    boolean unhideMode(List<Item> items) {
      if (items.isEmpty()) return false;
      for (Item it : items) if (!(!it.isFolder() && hidden(it.r))) return false;
      return true;
    }

    /** Hides or unhides the selection. The message line offers Undo. */
    void hideOrShow() {
      final List<Item> items = hideable(selected());
      if (items.isEmpty()) return;
      final boolean hide = !unhideMode(items);
      try {
        String names = applyHidden(items, hide);
        sayUndo((hide ? "Hidden: " : "Shown again: ") + names + (hide && !showHidden.isSelected() ? "  (Show hidden in the top bar shows it)" : ""),
            () -> {
              try {
                applyHidden(items, !hide);
                say((hide ? "Shown again: " : "Hidden again: ") + names, green);
              } catch (Throwable t) {
                say("NOT changed: " + reason(t), red);
              }
            });
      } catch (Throwable t) {
        say("NOT changed: " + reason(t), red);
      }
    }

    String applyHidden(List<Item> items, boolean hide) throws IOException {
      List<String> names = new ArrayList<>();
      for (Item it : items) {
        if (it.isFolder()) {
          setHidden(dir, it.caseId, null, hide);
          names.add(it.caseId);
        } else {
          setHidden(dir, it.caseId, verOf(it.r[COL_ID]), hide);
          names.add(shown(it.r[COL_ID]));
        }
      }
      if (!hide) {   // a hidden project row is unhidden together with its runs
        Map<String, String> m = readIdentity(studyFile(dir));
        if (m.remove("hidden") != null) Fs.write(studyFile(dir), identityText(m));
      }
      reload();
      return String.join(", ", names);
    }

    void sayUndo(String s, Runnable undo) {
      say(s, green);
      undoAction = undo;
      undoBtn.setVisible(true);
    }

    void changeFolder() {
      try {
        Path d = Ui.chooseDir("Tracker: project folder (it holds " + STUDY_FILE + ")", dir);
        Path st = isStudy(d) ? d : studyDirOf(d.resolve("x"));
        if (st == null) {
          say(d.getFileName() + " is not a project folder (no " + STUDY_FILE + ")", red);
          return;
        }
        Fs.allow(st);
        dir = st;
        folded.clear();
        reload();
        say("Showing the runs of " + dir.getFileName(), grey);
      } catch (Throwable t) {
        if (!(t instanceof Cancel)) say("Cannot change folder: " + reason(t), red);
      }
    }

    void popup(java.awt.event.MouseEvent e) {
      if (!e.isPopupTrigger()) return;
      int row = table.rowAtPoint(e.getPoint());
      if (row >= 0 && !table.isRowSelected(row)) table.setRowSelectionInterval(row, row);
      showMenu(table, e.getX(), e.getY(), row >= 0);
    }

    /** The context menu of the selection (table or tree). */
    void showMenu(java.awt.Component on, int x, int y, boolean hasRow) {
      Item cur = current();
      int row = hasRow && cur != null ? view.indexOf(cur) : -1;
      javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
      javax.swing.JMenuItem openSim = new javax.swing.JMenuItem("Open in STAR-CCM+...");
      openSim.addActionListener(a -> openSelected());
      openSim.setEnabled(row >= 0 && !opening);
      javax.swing.JMenuItem open = new javax.swing.JMenuItem("Open folder");
      open.addActionListener(a -> openFolder());
      javax.swing.JMenuItem hide = new javax.swing.JMenuItem(hideBtn.getText(), hideBtn.getIcon());
      hide.addActionListener(a -> hideOrShow());
      open.setEnabled(row >= 0);
      hide.setEnabled(row >= 0 && hideBtn.isEnabled());
      javax.swing.JMenuItem ex = new javax.swing.JMenuItem("Unfold all folders");
      ex.addActionListener(a -> { folded.clear(); rebuild(); });
      javax.swing.JMenuItem co = new javax.swing.JMenuItem("Fold all folders");
      co.addActionListener(a -> { for (String f : folderRuns.keySet()) if (!f.isEmpty()) folded.add(f); rebuild(); });
      ex.setEnabled(groupBox.isSelected() && (folderRuns.size() > 1 || !folderRuns.containsKey("")));
      co.setEnabled(ex.isEnabled());
      javax.swing.JMenuItem copy = new javax.swing.JMenuItem("Copy reference (ID and path)   Ctrl+C");
      copy.addActionListener(a -> copyLinks());
      copy.setEnabled(row >= 0);
      int nSel = table.getSelectedRowCount();
      javax.swing.JMenu status = new javax.swing.JMenu(nSel > 1 ? "Set status of the " + nSel + " rows" : "Set status");
      for (String st : STATUSES) {
        javax.swing.JMenuItem si = new javax.swing.JMenuItem(st.isEmpty() ? "no status" : st);
        si.addActionListener(a -> setStatusAll(st));
        status.add(si);
      }
      status.setEnabled(row >= 0);
      final boolean caseRow = row >= 0 && view.get(row).isFolder();
      final String rowCase = row >= 0 ? view.get(row).caseId : null;
      final String runKey = row >= 0 && !caseRow ? view.get(row).r[COL_ID] : null;
      javax.swing.JMenuItem pin = new javax.swing.JMenuItem(runKey != null && pinned(runKey) ? "Remove star" : "Star");
      pin.addActionListener(a -> togglePin(runKey));
      pin.setEnabled(runKey != null);
      m.add(openSim);
      m.add(open);
      m.add(copy);
      m.addSeparator();
      m.add(status);
      m.add(pin);
      m.add(hide);
      if (on == table) {
        m.addSeparator();
        m.add(ex);
        m.add(co);
      }
      m.show(on, x, y);
    }

    // ----- look -----

    java.awt.Color rowBg(int row, boolean sel) {
      if (sel) return selBg;
      Item it = view.get(row);
      if (row == hoverRow) return hoverBg;
      if (it.isFolder()) return caseBg;
      int k = 0;
      for (int i = row - 1; i >= 0 && !view.get(i).isFolder(); i--) k++;
      return k % 2 == 0 ? java.awt.Color.WHITE : stripe;
    }

    /** Comment or description cell. Shows the first line formatted and "+n lines" in grey. The tooltip shows the
     *  whole text when the cell shows only part of it. */
    String tipHtml(String s) {
      return Md.lines(s).size() > 1 || s.length() > 60 ? "<html><head><style>" + viewerCss() + "</style></head><body style='width:440px'>"
          + Md.toHtml(s) + "</body></html>" : null;
    }

    String formatted(String s, boolean struck) {
      int more = Md.lines(s).size() - 1;
      String first = Md.firstLineHtml(s);
      return "<html>" + (struck ? "<s>" + first + "</s>" : first)
          + (more > 0 ? "&nbsp;&nbsp;<font color='#8A94A0'>+" + more + (more == 1 ? " line" : " lines") + "</font>" : "") + "</html>";
    }

    /** Folder headings are slightly taller than run rows. */
    void rowHeights() {
      for (int i = 0; i < view.size(); i++) table.setRowHeight(i, view.get(i).isFolder() ? 32 : 26);
    }

    final class Cells extends javax.swing.table.DefaultTableCellRenderer {
      private static final long serialVersionUID = 1L;
      @Override
      public java.awt.Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int row, int col) {
        super.getTableCellRendererComponent(t, v, sel, false, row, col);
        Item it = view.get(row);
        setBackground(rowBg(row, sel));
        setForeground(java.awt.Color.BLACK);
        setIcon(null);
        setToolTipText(null);
        setHorizontalAlignment(LEFT);
        setBorder(it.isFolder() && row > 0 ? BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0,
            new java.awt.Color(0xE3, 0xE6, 0xEA)), BorderFactory.createEmptyBorder(0, 6, 0, 6)) : BorderFactory.createEmptyBorder(0, 6, 0, 6));
        Font f = t.getFont();
        String s = v == null ? "" : String.valueOf(v);
        if (it.isFolder()) {
          setFont(f.deriveFont(Font.BOLD));
          if (col == T_ID) {
            setIcon(starIcon(trackerIcon(!folded.contains(it.folder) || filtering() ? 1 : 0), false, false));
            setToolTipText(dir.resolve(it.folder).toString());
            setIconTextGap(6);
          } else if (col == T_SAVED) {
            int n = folderRuns.getOrDefault(it.folder, 0);
            setFont(f);
            setForeground(grey);
            s = n + (n == 1 ? " run" : " runs");
          }
          setText(s);
          return this;
        }
        boolean h = hidden(it.r);
        boolean dropped = "dropped".equals(it.r[COL_STATUS]);
        setFont(f.deriveFont(h ? Font.ITALIC : Font.PLAIN));
        if (h || dropped) setForeground(grey);
        switch (col) {
          case T_ID: {
            setBorder(BorderFactory.createEmptyBorder(0, 24, 0, 6));
            setIcon(runIcon(s.equals(openId), pinned(s)));
            setToolTipText(pinned(s) ? "Starred (for you): click the star to remove" : "Click the star to keep this run on top (for you)");
            setIconTextGap(6);
            if (s.equals(openId)) setToolTipText("Open in STAR-CCM+ now");
            String nm = nameOf(it.r[COL_FILE]), itx = iterOf(it.r[COL_FILE]);
            setText("<html>" + html(shown(s)) + (nm.isEmpty() ? "" : "&nbsp;&nbsp;<b>" + html(nm) + "</b>")
                + (itx.isEmpty() ? "" : "&nbsp;&nbsp;<font color='#8A94A0'>it " + html(itx) + "</font>") + "</html>");
            setToolTipText(it.r[COL_FILE] + (s.equals(openId) ? "  (open in STAR-CCM+ now)" : ""));
            return this;
          }
          case T_COMMENT:
            if (s.isEmpty()) { setForeground(pale); setText("—"); }
            else { setText(formatted(s, dropped)); setToolTipText(tipHtml(s)); }
            return this;
          case T_BASED:
            if (s.isEmpty()) { setForeground(pale); setText("—"); }
            else if (byId(s) != null) {
              setText("<html><u>" + html(shown(s)) + "</u></html>");
              if (!sel && !h) setForeground(link);
              setToolTipText("Go to " + shown(s));
            } else setText(shown(s));
            return this;
          case T_FOLDER:
            if (s.isEmpty()) { setForeground(pale); setText("—"); }
            else { setText(s); setToolTipText(dir.resolve(s).toString()); }
            return this;
          default:
            setText(shortDate(s));
            setToolTipText(s);
            return this;
        }
      }
    }

    /** Status as a small coloured label. */
    final class Badge extends javax.swing.JComponent implements javax.swing.table.TableCellRenderer {
      private static final long serialVersionUID = 1L;
      String text = "";
      java.awt.Color bg = java.awt.Color.WHITE;
      boolean isFolder;
      @Override
      public java.awt.Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean foc, int row, int col) {
        isFolder = view.get(row).isFolder();
        text = isFolder ? "" : v == null ? "" : String.valueOf(v);
        bg = rowBg(row, sel);
        setFont(t.getFont());
        setToolTipText(view.get(row).isFolder() ? null : "Click to change the status");
        return this;
      }
      @Override protected void paintComponent(java.awt.Graphics g0) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(bg);
        g.fillRect(0, 0, getWidth(), getHeight());
        java.awt.FontMetrics fm = g.getFontMetrics(getFont());
        g.setFont(getFont());
        java.awt.Color[] c = statusColors(text);
        if (c == null) {
          if (text.isEmpty() && !isFolder) {
            g.setColor(pale);
            g.drawString("—", 8, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
          }
          g.dispose();
          return;
        }
        int tw = fm.stringWidth(text), h = fm.getHeight() + 2, y = (getHeight() - h) / 2;
        g.setColor(c[0]);
        g.fillRoundRect(6, y, tw + 16, h, h, h);
        g.setColor(c[1]);
        g.drawString(text, 14, y + (h + fm.getAscent() - fm.getDescent()) / 2);
        g.dispose();
      }
    }
  }

  // =====================================================================================================
  // Names: type prefixes, default names, prefix vs boundary type
  // =====================================================================================================

  /** Type prefixes. Columns: prefix, matching boundary classes ("*Interface*" matches any interface boundary), meaning.
   *  config/naming.csv replaces this list with the same columns. */
  static final String[][] DEFAULT_PREFIXES = {
      {"IN", "InletBoundary MassFlowBoundary StagnationBoundary FreeStreamBoundary", "inlet (velocity, mass flow, stagnation or free stream)"},
      {"OUT", "PressureBoundary OutletBoundary FreeStreamBoundary MassFlowBoundary", "outlet (pressure, flow-split, free stream or mass flow)"},
      {"OPEN", "PressureBoundary StagnationBoundary FreeStreamBoundary", "open boundary (pressure, stagnation or free stream)"},
      {"WALL", "WallBoundary", "wall"},
      {"SYM", "SymmetryBoundary", "symmetry plane"},
      {"IF", "*Interface*", "interface (contact between regions)"}};

  static volatile List<String[]> prefixes = Arrays.asList(DEFAULT_PREFIXES);

  static volatile Pattern prefixRx = Pattern.compile("^(IN|OUT|OPEN|WALL|SYM|IF)_");

  /** Reads config/naming.csv (built-in list when absent) into prefixes / prefixRx. */
  void loadPrefixes() {
    List<String[]> rows = new ArrayList<>();
    for (String[] r : config("naming.csv", new String[] {"prefix", "boundary_classes", "meaning"}, DEFAULT_PREFIXES)) {
      if (r[0] != null && r[0].trim().matches("[A-Za-z][A-Za-z0-9]*")) {
        rows.add(new String[] {r[0].trim(), r[1] == null ? "" : r[1].trim(), r[2] == null ? "" : r[2].trim()});
      }
    }
    if (rows.isEmpty()) rows = Arrays.asList(DEFAULT_PREFIXES);
    List<String> p = new ArrayList<>();
    for (String[] r : rows) p.add(Pattern.quote(r[0]));
    prefixes = rows;
    prefixRx = Pattern.compile("^(" + String.join("|", p) + ")_");
  }

  /** Prefix of a boundary name (IN, OUT, ...) from its surface part ("Part.IN_air" -> IN); null if none. */
  static String bcToken(String boundaryName) {
    String n = boundaryName.substring(boundaryName.lastIndexOf('.') + 1);
    Matcher m = prefixRx.matcher(n);
    return m.find() ? m.group(1) : null;
  }

  /** The prefix rule of a token, or null. */
  static String[] prefixRule(String token) {
    for (String[] r : prefixes) if (r[0].equals(token)) return r;
    return null;
  }

  /** True when the boundary class fits the prefix rule. */
  static boolean typeFits(String[] rule, String boundaryClass) {
    if (rule == null || rule[1].isEmpty()) return true;
    if (rule[1].startsWith("*")) return boundaryClass.contains(rule[1].replace("*", ""));
    return Arrays.asList(rule[1].split("\\s+")).contains(boundaryClass);
  }

  /** The prefix of interface boundaries (the rule with "*Interface*"), or null. */
  static String interfacePrefix() {
    for (String[] r : prefixes) if (r[1].startsWith("*")) return r[0];
    return null;
  }

  /** The prefix a boundary class suggests (first rule that lists it), or null. */
  static String prefixFor(String boundaryClass) {
    for (String[] r : prefixes) if (!r[1].startsWith("*") && Arrays.asList(r[1].split("\\s+")).contains(boundaryClass)) return r[0];
    for (String[] r : prefixes) if (r[1].startsWith("*") && boundaryClass.contains(r[1].replace("*", ""))) return r[0];
    return null;
  }

  /** True for a solid region. */
  /** A physics continuum with its regions and the models that decide where a field exists. */
  static final class Cont {
    Object c;
    String name = "", token = "";
    boolean fluid = true, energy = true, turb = true;
    final List<Object> regions = new ArrayList<>();

    /** Null when a field with this need exists in the continuum, else the reason. */
    String lacks(String need) {
      switch (need) {
        case "fluid": return fluid ? null : "solid";
        case "energy": return energy ? null : "no energy model";
        case "turbulence": return !fluid ? "solid" : turb ? null : "laminar";
        default: return null;
      }
    }

    /** E.g. "fluid · energy · turbulence". */
    String summary() {
      return (fluid ? "fluid" : "solid") + (energy ? "  \u00B7  energy" : "") + (fluid && turb ? "  \u00B7  turbulence" : fluid ? "  \u00B7  laminar" : "");
    }
  }

  /** What a field needs in a region: "fluid", "energy", "turbulence" or "" for any region. */
  static String fieldNeeds(String field) {
    String f = field.toLowerCase(Locale.ROOT).replace(" ", "");
    if (f.contains("turbulen")) return "turbulence";
    if (f.contains("temperature") || f.contains("heatflux") || f.contains("enthalpy")) return "energy";
    if (f.contains("velocity") || f.contains("pressure") || f.contains("courant") || f.contains("yplus") || f.contains("shearstress")
        || f.contains("mach") || f.contains("vorticity") || f.contains("massflux")) return "fluid";
    return "";
  }

  /** Regions by physics continuum, in region order. Regions without continuum are left out. */
  List<Cont> continua() {
    Map<Object, Cont> by = new LinkedHashMap<>();
    for (Region r : sim.getRegionManager().getRegions()) {
      Object pc = null;
      try { pc = r.getPhysicsContinuum(); } catch (Throwable t) { /* none */ }
      if (pc == null) continue;
      Cont k = by.get(pc);
      if (k == null) {
        k = new Cont();
        k.c = pc;
        k.name = nm(pc);
        k.token = objToken(k.name);
        k.fluid = !isSolid(r);
        boolean en = false, tu = false;
        try {
          for (Object m : ((Continuum) pc).getModelManager().getObjects()) {
            String c = cls(m);
            en |= c.contains("Energy") || c.contains("Enthalpy") || c.equals("SegregatedFluidTemperatureModel");
            tu |= c.contains("Turbulen") && !c.contains("Laminar");
          }
          k.energy = en;
          k.turb = tu;
        } catch (Throwable t) { /* models not readable: the field check decides */ }
        by.put(pc, k);
      }
      k.regions.add(r);
    }
    return new ArrayList<>(by.values());
  }

  /** The continuum of a region, or null. */
  static Cont contOf(List<Cont> conts, Object region) {
    for (Cont k : conts) if (k.regions.contains(region)) return k;
    return null;
  }

  static boolean isSolid(Region r) {
    try { return r.getRegionType() instanceof SolidRegion; } catch (Throwable t) { return false; }
  }

  /** True for a boundary that STAR-CCM+ creates for an interface, e.g. "IF_face5 [IF_test 1]". */
  static boolean isInterfaceBoundary(Boundary b) {
    return b instanceof DirectBoundaryInterfaceBoundary || cls(b).endsWith("InterfaceBoundary");   // the name check covers other interface boundary subclasses
  }

  /** True when the boundary belongs to an interface. */
  static boolean inInterface(Boundary b) {
    try { return !b.getDependentInterfaces().isEmpty(); } catch (Throwable t) { return false; }
  }

  /** Boundary type classes and their STAR-CCM+ names, for Set type in Names. */
  static final String[][] BOUNDARY_TYPES = {{"InletBoundary", "Velocity Inlet"}, {"MassFlowBoundary", "Mass Flow Inlet"},
      {"StagnationBoundary", "Stagnation Inlet"}, {"FreeStreamBoundary", "Free Stream"}, {"PressureBoundary", "Pressure Outlet"},
      {"OutletBoundary", "Flow-split Outlet"}, {"WallBoundary", "Wall"}, {"SymmetryBoundary", "Symmetry Plane"}};

  static String typeTitle(String cls) {
    for (String[] t : BOUNDARY_TYPES) if (t[0].equals(cls)) return t[1];
    return cls;
  }

  /** Boundaries by prefix token, for the default surfaces of Standard reports. With a fluid region present, solid
   *  region boundaries are left out, because the fluid side of a coupled wall is the one reported. */
  Map<String, List<Boundary>> boundariesByToken() {
    Map<String, List<Boundary>> out = new LinkedHashMap<>();
    boolean anyFluid = false;
    for (Region r : sim.getRegionManager().getRegions()) anyFluid |= !isSolid(r);
    for (Region r : sim.getRegionManager().getRegions()) {
      if (anyFluid && isSolid(r)) continue;
      for (Boundary b : r.getBoundaryManager().getBoundaries()) {
        if (isInterfaceBoundary(b)) continue;
        String t = bcToken(nm(b));
        if (t != null) out.computeIfAbsent(t, k -> new ArrayList<>()).add(b);
      }
    }
    return out;
  }

  /** User tag that excludes an object from the Names checks. It is stored in the simulation file. */
  static final String KEEP_TAG = "SimKit keep name";

  UserTag keepTag(boolean create) {
    TagManager tm = sim.get(TagManager.class);
    for (Object t : tm.getObjects()) if (t instanceof UserTag && KEEP_TAG.equals(nm(t))) return (UserTag) t;
    if (!create) return null;
    UserTag t = tm.createNewUserTag(KEEP_TAG);
    if (!KEEP_TAG.equals(nm(t))) t.setPresentationName(KEEP_TAG);
    return t;
  }

  boolean isKept(Object o, UserTag tag) {
    if (tag == null || !(o instanceof ClientServerObject)) return false;
    try { return sim.get(TagManager.class).getTags((ClientServerObject) o).contains(tag); } catch (Throwable t) { return false; }
  }

  /** Adds or removes the Keep name tag. Returns false when the object takes no tag. */
  boolean setKept(Object o, boolean on) {
    try {
      UserTag tag = keepTag(on);
      if (tag == null) return !on;
      List<Tag> one = Collections.singletonList((Tag) tag);
      if (on) sim.get(TagManager.class).addTags((ClientServerObject) o, one);
      else sim.get(TagManager.class).removeTags((ClientServerObject) o, one);
      return true;
    } catch (Throwable t) {
      log.na((on ? "keep name of " : "release name of ") + nm(o), t);
      return false;
    }
  }

  /** Default STAR-CCM+ names ("Report 3", "Plane Section 2", "Body 1", "Surface 12", "Default"). */
  static final Pattern DEFAULT_NAME = Pattern.compile("^(Default|Body|Surface|Part|Region|Interface|Report|Plot|Scene|Monitor|"
      + "Plane Section|Line Probe|Point Probe|Isosurface|Threshold|Block|Cylinder|Sphere|Cone)( [0-9]+)?$"
      + "|^[A-Z][A-Za-z]*( [A-Z][A-Za-z]*)* [0-9]+$");

  static boolean isDefaultName(String n) { return DEFAULT_NAME.matcher(n).find(); }

  /** One row of the Names table. kind is boundary, part surface, or the object type for default names. */
  static final class NameRow {
    Object o;
    String kind, path, name, state, proposed = "", typeClass = "";
    String group = "", issue = "";   // region, part or object type, and a short issue ("" when ok)
    String token = "";               // prefix of a boundary whose prefix does not match its type, for Set type
    int cat;                         // index in NAME_CATS
    boolean pick, problem, kept;
    Object report;                   // monitor rows: the report the monitor follows
    Object owner;                    // 3D-CAD rows: the CadModel
    String base = "";                // 3D-CAD default-name rows: the body name
  }

  static final String[] NAME_CATS = {"Boundaries", "Part surfaces", "Reports and plots", "Other objects", "3D-CAD faces"};
  static final int CAT_REPORTS = 2, CAT_OTHER = 3, CAT_CAD = 4;
  /** Order of the categories on the left of the Names window, as in the workflow from 3D-CAD to boundaries. */
  static final int[] NAME_ORDER = {CAT_CAD, 1, 0, CAT_REPORTS, CAT_OTHER};
  static final String[] NAME_CAT_HELP = {
      "The name prefix must match the boundary type (Set type changes the type, Rename the name). IF_ boundaries must be in an interface.",
      "Boundary names are created from part surface names. Rename before assigning parts to regions.",
      "Reports follow config/report_names.csv. Monitors follow their report. Plots have no prefix.",
      "Default names. Enter a name in New name.",
      "Faces without a name take the default face name of their body. Name inlet and outlet faces in 3D-CAD first."};

  /** The name part a prefix goes on: the last dot-separated part of a boundary name ("Body 1.Surface 12" -> "Surface 12"). */
  static String lastPart(String n) { return n.substring(n.lastIndexOf('.') + 1); }

  /** n with the prefix p on its last part (an existing type prefix is replaced). */
  static String withPrefix(String n, String p) {
    int i = n.lastIndexOf('.');
    String head = i < 0 ? "" : n.substring(0, i + 1), last = n.substring(i + 1);
    Matcher m = prefixRx.matcher(last);
    if (m.find()) last = last.substring(m.end());
    return head + p + "_" + last.trim().replaceAll("\\s+", "_");
  }

  /** Collects the Names rows: boundaries, part surfaces, reports, monitors, plots and other objects with default
   *  names. Rows with a proposed name are ticked. Read-only. */
  List<NameRow> nameRows() {
    loadPrefixes();
    List<NameRow> out = new ArrayList<>();
    try {
      for (Region r : sim.getRegionManager().getRegions()) {
        for (Boundary b : r.getBoundaryManager().getBoundaries()) {
          if (isInterfaceBoundary(b)) continue;
          NameRow x = new NameRow();
          x.o = b;
          x.kind = "boundary";
          x.name = nm(b);
          x.path = nm(r) + " / " + x.name;
          x.typeClass = cls(b.getBoundaryType());
          x.group = nm(r);
          x.cat = 0;
          boolean inIf = inInterface(b);
          String[] rule;
          String t = bcToken(x.name), bt = nm(b.getBoundaryType()).toLowerCase(Locale.ROOT);
          String sug = inIf ? interfacePrefix() : prefixFor(x.typeClass);
          if (t == null) {
            x.state = "no type prefix (" + nm(b.getBoundaryType()) + (inIf ? ", in an interface" : "") + ")";
            x.issue = "no prefix (" + (inIf ? "interface" : bt) + ")";
            x.problem = true;
            if (sug != null) x.proposed = withPrefix(x.name, sug);
          } else if ((rule = prefixRule(t)) != null && rule[1].startsWith("*")) {   // interface prefix, checked against the interfaces
            x.state = inIf ? "ok" : t + "_ boundary in no interface";
            x.issue = inIf ? "" : "not in an interface";
            x.problem = !inIf;
          } else if (!inIf && !typeFits(rule, x.typeClass)) {   // keep the name and flag the type
            x.state = t + "_ on a " + nm(b.getBoundaryType()) + " boundary";
            x.issue = t + "_ on " + bt;
            x.token = t;
            x.problem = true;
          } else {
            x.state = "ok";
          }
          out.add(x);
        }
      }
    } catch (Throwable t) { log.na("boundaries", t); }
    try {
      for (Object o : sim.get(SimulationPartManager.class).getParts()) {
        if (!(o instanceof GeometryPart)) continue;
        out.add(objectRow(o, "part", "Parts / " + nm(o), CAT_OTHER));
        try {
          for (Object ps : ((GeometryPart) o).getPartSurfaces()) {
            NameRow x = new NameRow();
            x.o = ps;
            x.kind = "part surface";
            x.name = nm(ps);
            x.path = nm(o) + " / " + x.name;
            x.group = nm(o);
            x.cat = 1;
            boolean def = isDefaultName(x.name);
            x.state = bcToken(x.name) != null ? (def ? "default name" : "ok") : def ? "default name, no type prefix" : "no type prefix";
            x.issue = "ok".equals(x.state) ? "" : def ? "default name" : "no prefix";
            x.problem = !"ok".equals(x.state);
            out.add(x);
          }
        } catch (Throwable t) { log.na("part surfaces of " + nm(o), t); }
      }
    } catch (Throwable t) { log.na("geometry parts", t); }
    try { for (Region r : sim.getRegionManager().getRegions()) out.add(objectRow(r, "region", "Regions / " + nm(r), CAT_OTHER)); }
    catch (Throwable t) { log.na("regions", t); }
    Map<String, Set<String>> taken = new HashMap<>();
    reportRows(out, taken);
    try {
      cadNameRows(out, taken);
      cadNotes = cadWarnings();
    } catch (Throwable t) { log.na("3D-CAD faces", t); }
    Object[][] more = {{"scene", null}, {"derived part", null}, {"field function", null}};
    try { more[0][1] = sim.getSceneManager().getScenes(); } catch (Throwable t) { log.na("scenes", t); }
    try { more[1][1] = sim.getPartManager().getObjects(); } catch (Throwable t) { log.na("derived parts", t); }
    try {
      List<Object> ffs = new ArrayList<>();
      for (Object f : sim.getFieldFunctionManager().getObjects()) if (f instanceof UserFieldFunction) ffs.add(f);
      more[2][1] = ffs;
    } catch (Throwable t) { log.na("field functions", t); }
    for (Object[] m : more) {
      if (!(m[1] instanceof Collection)) continue;
      for (Object o : (Collection<?>) m[1]) out.add(objectRow(o, (String) m[0], m[0] + " / " + nm(o), CAT_OTHER));
    }
    UserTag keep = null;
    try { keep = keepTag(false); } catch (Throwable t) { /* no tags */ }
    for (NameRow x : out) {
      if (!isKept(x.o, keep)) continue;
      x.kept = true;
      x.problem = false;
      x.issue = "kept";
      x.state = "kept: tag '" + KEEP_TAG + "'";
      x.proposed = "";
      x.token = "";
    }
    nameClashes(out, taken);
    for (NameRow x : out) x.pick = x.problem && !x.proposed.isEmpty() && !x.proposed.equals(x.name) && !"name in use".equals(x.issue);
    return out;
  }

  /** Report, monitor and plot rows. Reports follow the pattern of config/report_names.csv, monitors are named
   *  "<report> Monitor", plots have no pl_ prefix. Standard reports and their _mean reports are not checked. */
  void reportRows(List<NameRow> out, Map<String, Set<String>> taken) {
    Set<String> std = new HashSet<>();
    for (String[] d : STANDARD_REPORTS) std.add(d[0]);
    try { for (String[] d : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) if (d[0] != null) std.add(d[0].trim()); }
    catch (Throwable t) { /* built-in list only */ }
    Map<Object, String> rule = new HashMap<>();
    String pre = "r_";
    try {
      ObjNames n = objNames();
      int b = n.pattern.indexOf('{');
      pre = b < 0 ? "" : n.pattern.substring(0, b);
      for (ObjRow r : objState(n, objQuantities(n), objTargets()).renames) rule.put(r.report, r.name);
    } catch (Throwable t) { log.na("report naming rule", t); }
    try {
      for (Object r : sim.getReportManager().getObjects()) {
        String name = nm(r);
        taken.computeIfAbsent("report", k -> new HashSet<>()).add(name);
        NameRow x = defaultRow(r, "report", "Reports / " + name, CAT_REPORTS);
        x.group = "Reports";
        x.state = reportDetail(r);
        if (std.contains(name) || name.endsWith("_mean") && std.contains(name.substring(0, name.length() - 5))) {
          x.issue = "";
          x.problem = false;
          x.state = "standard report. " + x.state;
        } else if (rule.containsKey(r)) {
          x.issue = "not the rule";
          x.proposed = rule.get(r);
        } else if (isDefaultName(name)) {
          x.issue = "default name";
        } else if (!pre.isEmpty() && !name.startsWith(pre)) {
          x.issue = "no " + pre + " prefix";
          x.proposed = pre + objToken(name);
        } else {
          x.issue = "";
          x.problem = false;
        }
        out.add(x);
      }
    } catch (Throwable t) { log.na("reports", t); }
    try {
      for (Object m : sim.getMonitorManager().getObjects()) {
        Object rep = m instanceof ReportMonitor ? Reflect.tryCall(m, "getReport") : null;
        String name = nm(m);
        taken.computeIfAbsent("monitor", k -> new HashSet<>()).add(name);
        if (rep == null) {
          NameRow x = objectRow(m, "monitor", "Monitors / " + name, CAT_REPORTS);
          x.group = "Monitors";
          out.add(x);
          continue;
        }
        String want = nm(rep) + " Monitor";
        NameRow x = defaultRow(m, "monitor", "Monitors / " + name, CAT_REPORTS);
        x.group = "Monitors";
        if (name.equals(want)) {
          x.issue = "";
          x.problem = false;
          x.state = "monitor of " + nm(rep);
          out.add(x);
          continue;
        }
        x.issue = "not the report name";
        x.state = "monitor of " + nm(rep);
        x.proposed = want;
        x.report = rep;
        out.add(x);
      }
    } catch (Throwable t) { log.na("monitors", t); }
    try {
      for (Object p : sim.getPlotManager().getObjects()) {
        String name = nm(p);
        taken.computeIfAbsent("plot", k -> new HashSet<>()).add(name);
        NameRow x = defaultRow(p, "plot", "Plots / " + name, CAT_REPORTS);
        x.group = "Plots";
        if ("ResidualPlot".equals(cls(p))) {
          x.issue = "";
          x.problem = false;
          x.state = "ok";
        } else if (name.startsWith("pl_")) {
          x.issue = "pl_ prefix";
          String key = name.substring(3);
          x.proposed = plotName(key);
        } else if (isDefaultName(name)) {
          Collection<?> ms = p instanceof MonitorPlot ? ((MonitorPlot) p).getObjects() : Collections.emptyList();
          if (ms.size() == 1) {
            Object rep = Reflect.tryCall(ms.iterator().next(), "getReport");
            if (rep != null) x.proposed = nm(rep).replaceFirst("^r_", "");
          }
        } else {
          x.issue = "";
          x.problem = false;
          x.state = "ok";
        }
        out.add(x);
      }
    } catch (Throwable t) { log.na("plots", t); }
  }

  /** Type, field and objects of a report, for the tooltip of its row. */
  static String reportDetail(Object r) {
    String c = cls(r).replaceFirst("Report$", "");
    Object ff = Reflect.tryCall(r, "getFieldFunction");
    List<String> parts = new ArrayList<>();
    try { for (Object p : partsOf(r)) parts.add(nm(p)); } catch (Throwable t) { /* no parts */ }
    return c + (ff == null ? "" : " of " + nm(ff)) + (parts.isEmpty() ? "" : " on " + Fmt.cut(String.join(", ", parts), 80));
  }

  /** Marks a proposal that equals the name of another object of the same kind (taken, by kind) or another
   *  proposal as "name in use". Boundaries and part surfaces are not checked. */
  static void nameClashes(List<NameRow> rows, Map<String, Set<String>> taken) {
    Map<String, Set<String>> wanted = new HashMap<>();
    for (NameRow x : rows) {
      if (x.proposed.isEmpty() || x.proposed.equals(x.name) || x.cat < CAT_REPORTS) continue;
      String k = x.cat == CAT_CAD ? "cad|" + x.group : x.kind;   // 3D-CAD names must differ on one body only
      if (taken.getOrDefault(k, Collections.emptySet()).contains(x.proposed) || !wanted.computeIfAbsent(k, z -> new HashSet<>()).add(x.proposed)) {
        x.issue = "name in use";
        x.state = "'" + x.proposed + "' is the name of another " + x.kind + ". Enter another name.";
      }
    }
  }

  /** A row for an object whose only check is a default name. */
  NameRow objectRow(Object o, String kind, String path, int cat) {
    NameRow x = defaultRow(o, kind, path, cat);
    if (!isDefaultName(x.name)) {
      x.issue = "";
      x.state = "ok";
      x.problem = false;
    }
    return x;
  }

  NameRow defaultRow(Object o, String kind, String path, int cat) {
    NameRow x = new NameRow();
    x.o = o;
    x.kind = kind;
    x.name = nm(o);
    x.path = path;
    x.state = "default name";
    x.issue = "default name";
    x.cat = cat;
    x.group = kind.substring(0, 1).toUpperCase(Locale.ROOT) + kind.substring(1) + "s";
    x.problem = true;
    return x;
  }

  /** Batch test of the report, monitor and plot rows and of Keep name, on objects made in memory. */
  void testNames() {
    try {
      ExpressionReport ex = sim.getReportManager().createReport(ExpressionReport.class);
      ex.setPresentationName("x names expr");
      ex.setDefinition("1.0");
      Monitor m = ex.createMonitor();
      ((NamedObject) m).setPresentationName("x names monitor");
      MonitorPlot p = sim.getPlotManager().createMonitorPlot(Collections.singletonList(m), "pl_T_max");
      if (!"pl_T_max".equals(nm(p))) p.setPresentationName("pl_T_max");
      for (NameRow x : nameRows()) {
        if (x.cat < CAT_REPORTS || !x.problem && !x.kept) continue;
        log.line("names: " + NAME_CATS[x.cat] + " / " + x.group + ": " + x.name + " [" + x.issue + "]"
            + (x.proposed.isEmpty() ? "" : " -> " + x.proposed) + (x.pick ? " (ticked)" : ""));
      }
      log.line("names: keep " + nm(ex) + ": " + setKept(ex, true));
      for (NameRow x : nameRows()) if (x.o == ex) log.line("names: after keep: " + x.name + " [" + x.issue + "] problem " + x.problem);
      log.line("names: release " + nm(ex) + ": " + setKept(ex, false));
      for (NameRow x : nameRows()) if (x.o == ex) log.line("names: after release: " + x.name + " [" + x.issue + "]");
      ExpressionReport ex2 = sim.getReportManager().createReport(ExpressionReport.class);
      ex2.setPresentationName("x names expr 2");
      ex2.setDefinition("2.0");
      Object[] mp = monitorsAndPlot(Collections.singletonList((Object) ex2), "T_max", "pl_T_max");
      List<String> pl = new ArrayList<>();
      for (Object q : sim.getPlotManager().getObjects()) if (q instanceof MonitorPlot) pl.add(nm(q) + " (" + ((MonitorPlot) q).getObjects().size() + ")");
      log.line("names: plot reused: " + (mp[1] == p) + "; plots " + pl);
    } catch (Throwable t) { log.na("names test", t); }
  }

  /** Prints the Names table to the log for batch tests. */
  void logNames() {
    List<NameRow> rows = nameRows();
    int bad = 0;
    for (NameRow x : rows) {
      if (x.problem) bad++;
      log.line(String.format(Locale.ROOT, "names: %-13s %-45s %-36s %s", x.kind, Fmt.cut(x.path, 45), x.state,
          x.proposed.isEmpty() ? "" : "-> " + x.proposed));
    }
    log.line("names: " + rows.size() + " row(s), " + bad + " issue(s); prefixes " + prefixRx.pattern());
  }

  /** Names tool, opened on the first category with issues. */
  void toolNames() {
    toolNames(-1);
  }

  /** Names tool. startCat is the category shown first, -1 for the first one with issues. Reports are renamed
   *  first, with their references in expressions and their monitor; a monitor row then gets the new report name. */
  void toolNames(int startCat) {
    final List<NameRow> rows = nameRows();
    final int[] total = {0}, types0 = {0};
    Ui.edt(() -> namesWindow(rows, startCat, list -> {
      int n = 0, bad = 0, refs = 0, cad = 0;
      List<NameRow> order = new ArrayList<>(list);
      order.sort((a, b) -> Boolean.compare(!a.kind.equals("report"), !b.kind.equals("report")));
      for (NameRow x : order) {
        try {
          String nn = x.proposed.trim();
          if (x.report != null) {
            if (!nm(x.o).equals(x.name)) continue;   // renamed with its report
            if (nn.endsWith(" Monitor")) nn = nm(x.report) + " Monitor";   // the report may be renamed in this run
          }
          if (x.cat == CAT_CAD) {
            if (cadApply(x, nn)) { n++; cad++; } else bad++;
            continue;
          }
          ((NamedObject) x.o).setPresentationName(nn);
          log.line("  renamed " + x.kind + " " + x.path + " -> " + nn);
          if (x.kind.equals("report")) refs += objRenameRefs(x.name, nn);
          n++;
        } catch (Throwable t) {
          log.na("rename " + x.path, t);
          bad++;
        }
      }
      total[0] += n;
      return plural(n, "object", "objects") + " renamed" + (refs > 0 ? ", " + plural(refs, "expression", "expressions") + " updated" : "")
          + "." + (cad > 0 ? cadPartsNote() : "") + (bad > 0 ? " " + bad + " failed: see the Output window." : "") + " Undo is not available.";
    }, (list, types) -> {
      int n = 0, bad = 0;
      for (NameRow x : list) {
        String c = types.get(x.token);
        try {
          Class<?> k = Class.forName("star.common." + c);
          ((Boundary) x.o).setBoundaryType((Class) k);
          log.line("  boundary type " + x.path + ": " + typeTitle(x.typeClass) + " -> " + typeTitle(c));
          n++;
        } catch (Throwable t) {
          log.na("boundary type of " + x.path, t);
          bad++;
        }
      }
      types0[0] += n;
      return (n == 1 ? "1 boundary type set." : n + " boundary types set.") + (bad > 0 ? " " + bad + " failed: see the Output window." : "")
          + " Their values are reset to the defaults of the new type.";
    }, (list, on) -> {
      int n = 0, bad = 0;
      for (NameRow x : list) if (setKept(x.o, on)) n++; else bad++;
      return plural(n, "name", "names") + (on ? " kept." : " released.") + (bad > 0 ? " " + bad + " objects take no tag." : "");
    }, this::nameRows));
    result((total[0] == 0 ? "no objects renamed" : total[0] + " object(s) renamed") + (types0[0] > 0 ? ", " + types0[0] + " boundary type(s) set" : ""));
  }

  /** Names window, built on the Swing thread. Rename calls 'rename' for the ticked rows with a new name in a
   *  worker thread, then 'reload' reads the rows again. */
  Boolean namesWindow(final List<NameRow> all, int startCat, final java.util.function.Function<List<NameRow>, String> rename,
      final java.util.function.BiFunction<List<NameRow>, Map<String, String>, String> setType,
      final java.util.function.BiFunction<List<NameRow>, Boolean, String> keep,
      final java.util.function.Supplier<List<NameRow>> reload) {
    final int[] issues = new int[NAME_CATS.length], totals = new int[NAME_CATS.length];
    final Runnable recount = () -> {
      Arrays.fill(issues, 0);
      Arrays.fill(totals, 0);
      for (NameRow x : all) { totals[x.cat]++; if (x.problem) issues[x.cat]++; }
    };
    recount.run();
    final int[] cat = {0};
    boolean anyCad = false;
    for (NameRow x : all) anyCad |= x.cat == CAT_CAD;
    final boolean hasCad = anyCad;
    cat[0] = 1;
    for (int c : NAME_ORDER) if (issues[c] > 0 && (c != CAT_CAD || hasCad)) { cat[0] = c; break; }
    if (startCat >= 0 && startCat < NAME_CATS.length) cat[0] = startCat;
    final List<Object> view = new ArrayList<>();   // String for a group heading, else NameRow
    final Set<String> folded = new HashSet<>();
    final JTextField search = Ui.hintField("", "Filter by name", 20);
    final javax.swing.JCheckBox onlyIssues = new javax.swing.JCheckBox("Issues only", true);
    onlyIssues.setOpaque(false);
    final JLabel catTitle = new JLabel(" "), catHelp = Ui.muted(" "), ticked = Ui.muted(" "), cadWarn = new JLabel(" ");
    cadWarn.setForeground(Ui.AMBER);
    catTitle.setFont(catTitle.getFont().deriveFont(Font.BOLD, 15f));
    final JButton apply = Ui.primary("Rename");
    final JButton typeBtn = new JButton("Set type");
    final JButton keepBtn = new JButton("Keep name");
    keepBtn.setToolTipText("Tags the ticked objects '" + KEEP_TAG + "'. Names does not check them again.");
    typeBtn.setToolTipText("Sets the boundary type from the name prefix on the ticked boundaries (the name is kept)");
    apply.putClientProperty("simkit.stay", Boolean.TRUE);
    apply.setToolTipText("Macros that use the old names need the new names.");
    final String[] lastMsg = {null};   // result of the last Rename, shown until the next tick change
    final JButton useAll = Ui.link("Tick all proposed");
    useAll.setToolTipText("Ticks the rows shown that have a proposed name");
    final java.awt.Color amber = new java.awt.Color(0x8A, 0x5A, 0x00), amberBg = new java.awt.Color(0xFF, 0xF1, 0xD6),
        red = new java.awt.Color(0xB4, 0x23, 0x18), redBg = new java.awt.Color(0xFD, 0xE2, 0xE0),
        grey = new java.awt.Color(0x4A, 0x55, 0x63), greyBg = new java.awt.Color(0xEC, 0xEF, 0xF3),
        green = new java.awt.Color(0x2E, 0x6B, 0x2E), headBg = new java.awt.Color(0xF2, 0xF4, 0xF7);

    final javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return view.size(); }
      @Override public int getColumnCount() { return 4; }
      @Override public String getColumnName(int c) { return new String[] {"", "Name", "Issue", "New name"}[c]; }
      @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int c) { return c == 0 || c == 3 && view.get(r) instanceof NameRow; }
      @Override public Object getValueAt(int r, int c) {
        Object o = view.get(r);
        if (o instanceof String) {   // a heading is ticked when every row of its group is ticked
          if (c != 0) return c == 1 ? o : "";
          List<NameRow> g = groupRows((String) o);
          for (NameRow x : g) if (!x.pick) return false;
          return !g.isEmpty();
        }
        NameRow x = (NameRow) o;
        return c == 0 ? x.pick : c == 1 ? x.name : c == 2 ? x.issue : x.proposed;
      }
      @Override public void setValueAt(Object v, int r, int c) {
        Object o = view.get(r);
        boolean on = Boolean.TRUE.equals(v);
        if (o instanceof String) {   // a heading ticks or unticks every row of its group
          for (NameRow x : groupRows((String) o)) x.pick = on;
          fireTableRowsUpdated(0, view.size() - 1);   // keeps the selection
          return;
        }
        NameRow x = (NameRow) o;
        if (c == 0) x.pick = on;
        if (c == 3) { x.proposed = String.valueOf(v).trim(); if (hasNew(x)) x.pick = true; }
        fireTableRowsUpdated(0, view.size() - 1);   // updates the heading tick and keeps the selection
      }

      boolean hasNew(NameRow x) { return !x.proposed.isEmpty() && !x.proposed.equals(x.name); }

      List<NameRow> groupRows(String g) {
        List<NameRow> out = new ArrayList<>();
        for (Object k : view) if (k instanceof NameRow && ((NameRow) k).group.equals(g)) out.add((NameRow) k);
        return out;
      }
    };
    final JTable t = new JTable(model);
    final Runnable count = () -> {
      int n = 0, m = 0, k = 0, anyType = 0;
      for (NameRow x : all) {
        if (!x.token.isEmpty()) anyType++;
        if (!x.pick) continue;
        if (!x.proposed.isEmpty() && !x.proposed.equals(x.name)) n++;
        else if (!x.token.isEmpty()) k++;
        else m++;
      }
      if (n + m + k > 0) lastMsg[0] = null;
      apply.setText(n == 0 ? "Rename" : n == 1 ? "Rename 1 object" : "Rename " + n + " objects");
      apply.setEnabled(n > 0);
      typeBtn.setVisible(anyType > 0);
      typeBtn.setText(k == 0 ? "Set type" : k == 1 ? "Set type on 1 boundary" : "Set type on " + k + " boundaries");
      typeBtn.setEnabled(k > 0);
      int pk = 0, kept = 0;
      for (NameRow x : all) if (x.pick) { pk++; if (x.kept) kept++; }
      keepBtn.setText(pk > 0 && kept == pk ? "Release name" : "Keep name");
      keepBtn.setEnabled(pk > 0);
      int all3 = n + m + k;
      ticked.setForeground(Ui.MUTED);
      ticked.setText(all3 == 0 && lastMsg[0] != null ? lastMsg[0] : all3 == 0 ? "No rows ticked."
          : (all3 == 1 ? "1 row ticked" : all3 + " rows ticked") + " (all categories)"
            + (m == 0 ? "." : "; " + m + " without a new name: set a prefix or enter a name."));
    };
    model.addTableModelListener(e -> count.run());
    final Runnable fill = () -> {
      if (t.isEditing()) t.getCellEditor().stopCellEditing();
      String q = search.getText().trim().toLowerCase(Locale.ROOT);
      Map<String, List<NameRow>> groups = new LinkedHashMap<>();
      for (NameRow x : all) {
        if (x.cat != cat[0] || onlyIssues.isSelected() && !x.problem) continue;
        if (!q.isEmpty() && !(x.name + " " + x.group + " " + x.proposed).toLowerCase(Locale.ROOT).contains(q)) continue;
        groups.computeIfAbsent(x.group, k -> new ArrayList<>()).add(x);
      }
      view.clear();
      for (Map.Entry<String, List<NameRow>> g : groups.entrySet()) {
        view.add(g.getKey());
        if (!folded.contains(g.getKey()) || !q.isEmpty()) view.addAll(g.getValue());
      }
      model.fireTableDataChanged();
      catTitle.setText(NAME_CATS[cat[0]]);
      keepBtn.setVisible(cat[0] != CAT_CAD);
      List<String> cw = cadNotes;
      cadWarn.setVisible(cat[0] == CAT_CAD && !cw.isEmpty());
      cadWarn.setText(cw.isEmpty() ? " " : "<html>" + Html.esc(String.join("\n", cw)).replace("\n", "<br>") + "</html>");
      catHelp.setText("<html><div style='width:560px'>" + Html.esc(NAME_CAT_HELP[cat[0]]) + "</div></html>");
      useAll.setEnabled(view.stream().anyMatch(o -> o instanceof NameRow && !((NameRow) o).proposed.isEmpty()));
    };

    // ----- Table rendering -----
    t.setRowHeight(26);
    t.setShowVerticalLines(false);
    t.setGridColor(new java.awt.Color(0xEC, 0xEE, 0xF1));
    t.setFillsViewportHeight(true);
    t.setTableHeader(null);
    t.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
    t.getColumnModel().getColumn(0).setMaxWidth(30);
    t.getColumnModel().getColumn(1).setPreferredWidth(300);
    t.getColumnModel().getColumn(2).setPreferredWidth(190);
    t.getColumnModel().getColumn(3).setPreferredWidth(300);
    t.setDefaultRenderer(String.class, new javax.swing.table.DefaultTableCellRenderer() {
      private static final long serialVersionUID = 1L;
      java.awt.Color tagBg;
      @Override public java.awt.Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean f, int r, int c) {
        super.getTableCellRendererComponent(tb, v, false, false, r, c);
        tagBg = null;
        setFont(tb.getFont().deriveFont(Font.PLAIN));
        setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
        Object o = view.get(r);
        boolean rowSel = tb.isRowSelected(r);
        setBackground(o instanceof String ? headBg : rowSel ? Ui.PALE : java.awt.Color.WHITE);
        setForeground(java.awt.Color.BLACK);
        if (o instanceof String) {
          if (c == 1) {
            int n = 0, k = 0;
            for (NameRow x : all) if (x.cat == cat[0] && x.group.equals(o)) { n++; if (x.problem) k++; }
            setText("<html><b>" + (folded.contains(o) ? "\u25B8 " : "\u25BE ") + Html.esc((String) o) + "</b>&nbsp;&nbsp;<font color='#6B7580'>"
                + (k == 0 ? "no issues" : k == 1 ? "1 issue" : k + " issues") + (n > k ? ", " + (n - k) + " ok" : "") + "</font></html>");
            setBorder(BorderFactory.createEmptyBorder(0, 2, 0, 8));
          } else setText("");
          return this;
        }
        NameRow x = (NameRow) o;
        if (c == 1 && x.name.isEmpty()) {
          setText("no default name");
          setForeground(Ui.MUTED);
          setBorder(BorderFactory.createEmptyBorder(0, 18, 0, 8));
          setToolTipText(x.path);
        } else if (c == 1) {
          int i = x.name.lastIndexOf('.');
          setText(i < 0 ? x.name : "<html><font color='#8A94A0'>" + Html.esc(x.name.substring(0, i + 1)) + "</font>"
              + Html.esc(x.name.substring(i + 1)) + "</html>");
          setBorder(BorderFactory.createEmptyBorder(0, 18, 0, 8));
          setToolTipText(x.path);
        } else if (c == 2) {
          String is = x.issue.isEmpty() ? "ok" : x.issue;
          setText(is);
          setFont(tb.getFont().deriveFont(Font.BOLD, 11f));
          boolean mism = x.issue.contains("_ on ") || x.issue.equals("name in use");
          boolean quiet = x.issue.startsWith("default") || x.kept;
          setForeground(x.issue.isEmpty() ? green : mism ? red : quiet ? grey : amber);
          tagBg = x.issue.isEmpty() ? null : mism ? redBg : quiet ? greyBg : amberBg;
          setToolTipText(x.token.isEmpty() ? x.state : x.state + ". Tick the row and use Set type, or enter a new name.");
        } else {
          boolean has = !x.proposed.isEmpty() && !x.proposed.equals(x.name);
          setText(has ? "\u2192  " + x.proposed : "\u2014");
          boolean longName = has && x.proposed.length() > 60;
          setForeground(longName ? amber : has ? (x.pick ? Ui.BLUE : new java.awt.Color(0x7F, 0x9C, 0xC4)) : new java.awt.Color(0xA8, 0xB0, 0xBA));
          setFont(tb.getFont().deriveFont(has && x.pick ? Font.BOLD : Font.PLAIN));
          setToolTipText(longName ? "Long name" : has ? (x.pick ? "Will be renamed" : "Proposed name. Tick the row to apply it.")
              : "F2 or double-click to enter a name");
        }
        return this;
      }
      @Override protected void paintComponent(java.awt.Graphics g) {
        if (tagBg != null) {
          java.awt.Graphics2D g2 = (java.awt.Graphics2D) g;
          g2.setColor(getBackground());
          g2.fillRect(0, 0, getWidth(), getHeight());
          g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
          int w = Math.min(getWidth() - 10, g2.getFontMetrics(getFont()).stringWidth(getText()) + 16);
          g2.setColor(tagBg);
          g2.fillRoundRect(4, 4, w, getHeight() - 8, getHeight() - 8, getHeight() - 8);
          setOpaque(false);
          super.paintComponent(g);
          setOpaque(true);
          return;
        }
        super.paintComponent(g);
      }
    });
    javax.swing.table.TableCellRenderer boxes = t.getDefaultRenderer(Boolean.class);
    t.setDefaultRenderer(Boolean.class, (tb, v, sel, foc, r, c) -> {
      java.awt.Component k = boxes.getTableCellRendererComponent(tb, v, false, false, r, c);
      Object o = view.get(r);
      k.setBackground(o instanceof String ? headBg : tb.isRowSelected(r) ? Ui.PALE : java.awt.Color.WHITE);
      k.setEnabled(true);
      return k;
    });
    t.addMouseListener(new java.awt.event.MouseAdapter() {
      @Override public void mouseClicked(java.awt.event.MouseEvent e) {   // a click on a heading folds or unfolds its group
        int r = t.rowAtPoint(e.getPoint());
        if (r < 0 || !(view.get(r) instanceof String) || t.columnAtPoint(e.getPoint()) == 0) return;
        String g = (String) view.get(r);
        if (!folded.remove(g)) folded.add(g);
        fill.run();
      }
    });

    // ----- Category list -----
    final JPanel cats = new JPanel();
    cats.setLayout(new javax.swing.BoxLayout(cats, javax.swing.BoxLayout.Y_AXIS));
    cats.setBackground(java.awt.Color.WHITE);
    cats.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, Ui.LINE),
        BorderFactory.createEmptyBorder(10, 8, 10, 8)));
    final List<JButton> catBtns = new ArrayList<>();
    final JPanel[] prefixBarRef = {null};
    final Runnable paintCats = () -> {
      for (int c = 0; c < catBtns.size(); c++) {
        JButton cb = catBtns.get(c);
        if (cb == null) continue;
        boolean on = c == cat[0];
        cb.setText("<html><b>" + NAME_CATS[c] + "</b><br><font color='" + (issues[c] > 0 ? "#8A5A00" : "#2E6B2E") + "'>"
            + (issues[c] > 0 ? (issues[c] == 1 ? "1 issue" : issues[c] + " issues") : totals[c] == 0 ? "none" : "no issues") + "</font>"
            + "<font color='#8A94A0'>" + (totals[c] > 0 ? "  \u00B7  " + totals[c] + " total" : "") + "</font></html>");
        cb.setBackground(on ? Ui.PALE : java.awt.Color.WHITE);
        cb.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, on ? Ui.BLUE : java.awt.Color.WHITE),
            BorderFactory.createEmptyBorder(8, 10, 8, 10)));
      }
    };
    for (int c = 0; c < NAME_CATS.length; c++) catBtns.add(null);
    for (int c : NAME_ORDER) {
      if (c == CAT_CAD && !hasCad) continue;
      final int cc = c;
      JButton cb = new JButton();
      cb.setHorizontalAlignment(javax.swing.SwingConstants.LEFT);
      cb.setFocusPainted(false);
      cb.setContentAreaFilled(true);
      cb.setOpaque(true);
      cb.setAlignmentX(0f);
      cb.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, 56));
      cb.addActionListener(e -> { cat[0] = cc; search.setText(""); folded.clear(); paintCats.run(); fill.run();
        prefixBarRef[0].setVisible(cc < CAT_REPORTS || cc == CAT_CAD); });
      catBtns.set(c, cb);
      cats.add(cb);
      cats.add(javax.swing.Box.createVerticalStrut(4));
    }
    cats.add(javax.swing.Box.createVerticalGlue());
    JLabel src = Ui.muted("<html><div style='width:170px'>Prefixes: " + (Files.isRegularFile(Fs.config("naming.csv")) ? "config/naming.csv"
        : "built-in") + "</div></html>");
    src.setAlignmentX(0f);
    cats.add(src);
    cats.setPreferredSize(new java.awt.Dimension(210, 10));
    paintCats.run();

    // ----- Category panel and table -----
    JPanel tools = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    tools.add(search);
    tools.add(javax.swing.Box.createHorizontalStrut(8));
    tools.add(onlyIssues);
    tools.add(javax.swing.Box.createHorizontalStrut(8));
    tools.add(useAll);
    final JPanel prefixBar = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    prefixBarRef[0] = prefixBar;
    prefixBar.add(Ui.muted("Set prefix on ticked rows:"));
    for (String[] p : prefixes) {
      java.awt.Color[] tc = tagColors(p[0]);
      JButton b = new JButton(p[0] + "_");
      b.setToolTipText(p[0] + "_: " + p[2] + ". Applies to the ticked rows shown (none ticked: the selected rows).");
      b.setFont(b.getFont().deriveFont(Font.BOLD, 11f));
      b.setForeground(tc[1]);
      b.setBackground(tc[0]);
      b.setOpaque(true);
      b.setFocusPainted(false);
      b.setBorder(BorderFactory.createEmptyBorder(4, 9, 4, 9));
      b.addActionListener(e -> {
        if (t.isEditing()) t.getCellEditor().stopCellEditing();
        List<NameRow> on = new ArrayList<>();
        for (Object o : view) if (o instanceof NameRow && ((NameRow) o).pick) on.add((NameRow) o);
        if (on.isEmpty()) for (int i : t.getSelectedRows()) if (view.get(i) instanceof NameRow) on.add((NameRow) view.get(i));
        for (NameRow x : on) {
          if (x.cat == CAT_CAD) x.proposed = cadName(p[0], x.name.isEmpty() ? x.base : x.name);
          else if (x.cat >= CAT_REPORTS) continue;
          else x.proposed = withPrefix(x.name, p[0]);
          x.pick = true;
        }
        if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);
      });
      prefixBar.add(b);
    }
    useAll.addActionListener(e -> {
      for (Object o : view) if (o instanceof NameRow && !((NameRow) o).proposed.isEmpty()) ((NameRow) o).pick = true;
      if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);
    });
    onlyIssues.addActionListener(e -> fill.run());
    search.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { fill.run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { fill.run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { fill.run(); }
    });
    JPanel head = new JPanel();
    head.setLayout(new javax.swing.BoxLayout(head, javax.swing.BoxLayout.Y_AXIS));
    for (javax.swing.JComponent k : new javax.swing.JComponent[] {catTitle, catHelp, cadWarn, tools, prefixBar}) {
      k.setAlignmentX(0f);
      head.add(k);
      head.add(javax.swing.Box.createVerticalStrut(k == catTitle ? 2 : 8));
    }
    JScrollPane sp = new JScrollPane(t);
    sp.getViewport().setBackground(java.awt.Color.WHITE);
    sp.getVerticalScrollBar().setUnitIncrement(16);
    sp.setBorder(BorderFactory.createLineBorder(new java.awt.Color(0xE3, 0xE7, 0xEC)));
    JPanel right = new JPanel(new BorderLayout(0, 6));
    right.setBorder(BorderFactory.createEmptyBorder(0, 14, 0, 0));
    right.add(head, BorderLayout.NORTH);
    right.add(sp, BorderLayout.CENTER);
    JPanel south = new JPanel(new BorderLayout(10, 0));
    south.add(ticked, BorderLayout.CENTER);
    JPanel southBtns = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
    southBtns.add(keepBtn);
    southBtns.add(typeBtn);
    south.add(southBtns, BorderLayout.EAST);
    right.add(south, BorderLayout.SOUTH);
    JPanel body = new JPanel(new BorderLayout());
    body.add(cats, BorderLayout.WEST);
    body.add(right, BorderLayout.CENTER);
    body.setPreferredSize(new java.awt.Dimension(1060, 560));
    prefixBar.setVisible(cat[0] < CAT_REPORTS || cat[0] == CAT_CAD);
    // keys: Space ticks, F2 edits the new name, Ctrl+A ticks all rows shown, Ctrl+F goes to the filter
    t.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(javax.swing.KeyStroke.getKeyStroke("F2"), "simkit.edit");
    t.getActionMap().put("simkit.edit", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) {
        int r = t.getSelectedRow();
        if (r >= 0 && view.get(r) instanceof NameRow && t.editCellAt(r, 3)) t.getEditorComponent().requestFocusInWindow();
      }
    });
    t.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(javax.swing.KeyStroke.getKeyStroke("ctrl A"), "simkit.tickAll");
    t.getActionMap().put("simkit.tickAll", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) {
        for (Object o : view) if (o instanceof NameRow) ((NameRow) o).pick = true;
        if (!view.isEmpty()) model.fireTableRowsUpdated(0, view.size() - 1);
      }
    });
    t.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(javax.swing.KeyStroke.getKeyStroke(' '), "simkit.tick");
    t.getActionMap().put("simkit.tick", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) {
        int[] sel = t.getSelectedRows();
        if (sel.length == 0) return;
        boolean on = !Boolean.TRUE.equals(model.getValueAt(sel[0], 0));
        for (int r : sel) model.setValueAt(on, r, 0);
      }
    });
    t.getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(javax.swing.KeyStroke.getKeyStroke("ctrl F"), "simkit.find");
    t.getActionMap().put("simkit.find", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) { search.requestFocusInWindow(); }
    });
    fill.run();
    count.run();
    final Runnable paintCatsRef = paintCats;
    final java.util.function.BiConsumer<String, java.util.function.Supplier<String>> work = (busy, job) -> {
      ticked.setForeground(Ui.MUTED);
      ticked.setText(busy);
      apply.setEnabled(false);
      typeBtn.setEnabled(false);
      keepBtn.setEnabled(false);
      Thread w = new Thread(() -> {   // STAR-CCM+ calls off the Swing thread
        String msg;
        List<NameRow> fresh = null;
        try {
          msg = job.get();
          fresh = reload == null ? null : reload.get();
        } catch (Throwable x) {
          msg = "Stopped: " + reason(x);
        }
        final String m = msg;
        final List<NameRow> f = fresh;
        javax.swing.SwingUtilities.invokeLater(() -> {
          if (f != null) {
            all.clear();
            all.addAll(f);
          }
          for (NameRow x : all) x.pick = false;
          recount.run();
          paintCatsRef.run();
          lastMsg[0] = m;
          fill.run();
          count.run();
        });
      }, "SimKit Names");
      w.setDaemon(true);
      w.start();
    };
    typeBtn.addActionListener(e -> {
      if (t.isEditing()) t.getCellEditor().stopCellEditing();
      final List<NameRow> go = new ArrayList<>();
      Map<String, Integer> byToken = new LinkedHashMap<>();
      for (NameRow x : all) if (x.pick && !x.token.isEmpty()) { go.add(x); byToken.merge(x.token, 1, Integer::sum); }
      if (go.isEmpty()) return;
      JPanel p = new JPanel(new GridLayout(0, 2, 10, 6));
      final Map<String, javax.swing.JComboBox<String>> combos = new LinkedHashMap<>();
      for (Map.Entry<String, Integer> en : byToken.entrySet()) {
        String[] rule = prefixRule(en.getKey());
        List<String> titles = new ArrayList<>();
        for (String c : rule == null ? new String[0] : rule[1].split("\\s+")) if (!c.isEmpty()) titles.add(typeTitle(c));
        javax.swing.JComboBox<String> cb = new javax.swing.JComboBox<>(titles.toArray(new String[0]));
        combos.put(en.getKey(), cb);
        p.add(new JLabel(en.getKey() + "_  (" + en.getValue() + (en.getValue() == 1 ? " boundary)" : " boundaries)")));
        p.add(cb);
      }
      JPanel box = new JPanel(new BorderLayout(0, 10));
      box.add(p, BorderLayout.CENTER);
      box.add(new JLabel("<html><div style='width:360px'>The values of these boundaries are reset to the defaults of the new type. "
          + "The names are not changed.</div></html>"), BorderLayout.SOUTH);
      int ok = JOptionPane.showConfirmDialog(t, box, "Set boundary type", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
      if (ok != JOptionPane.OK_OPTION) return;
      final Map<String, String> types = new HashMap<>();
      for (Map.Entry<String, javax.swing.JComboBox<String>> en : combos.entrySet()) {
        String title = String.valueOf(en.getValue().getSelectedItem());
        for (String[] bt : BOUNDARY_TYPES) if (bt[1].equals(title)) types.put(en.getKey(), bt[0]);
      }
      go.removeIf(x -> !types.containsKey(x.token));
      if (go.isEmpty()) return;
      work.accept(go.size() == 1 ? "Setting 1 boundary type..." : "Setting " + go.size() + " boundary types...", () -> setType.apply(go, types));
    });
    keepBtn.addActionListener(e -> {
      if (t.isEditing()) t.getCellEditor().stopCellEditing();
      final List<NameRow> go = new ArrayList<>();
      boolean allKept = true;
      for (NameRow x : all) if (x.pick) { go.add(x); allKept &= x.kept; }
      if (go.isEmpty()) return;
      final boolean on = !allKept;
      work.accept((on ? "Keeping " : "Releasing ") + plural(go.size(), "name", "names") + "...", () -> keep.apply(go, on));
    });
    apply.addActionListener(e -> {
      if (t.isEditing()) t.getCellEditor().stopCellEditing();
      final List<NameRow> go = new ArrayList<>();
      for (NameRow x : all) {
        if (!x.pick || x.proposed.trim().isEmpty() || x.proposed.trim().equals(x.name)) continue;
        if (x.proposed.contains("/") || x.proposed.contains("\\")) {
          ticked.setText("Invalid name '" + x.proposed + "': / and \\ are not allowed.");
          ticked.setForeground(Ui.RED);
          return;
        }
        go.add(x);
      }
      if (go.isEmpty()) return;
      work.accept(go.size() == 1 ? "Renaming 1 object..." : "Renaming " + go.size() + " objects...", () -> rename.apply(go));
    });
    return Ui.sheet("Names", "Only ticked rows are renamed.", body, apply, null);
  }

  // ----- 3D-CAD face names -----

  List<star.cadmodeler.CadModel> cadModels() {
    List<star.cadmodeler.CadModel> out = new ArrayList<>();
    try {
      for (Object o : sim.get(star.cadmodeler.SolidModelManager.class).getObjects()) {
        if (o instanceof star.cadmodeler.CadModel) out.add((star.cadmodeler.CadModel) o);
      }
    } catch (Throwable t) { /* no 3D-CAD module */ }
    return out;
  }

  /** Face name <prefix>_<name>. An existing type prefix of the name is replaced; blanks, dots and slashes become '_'. */
  static String cadName(String prefix, String name) {
    String n = name.trim();
    Matcher m = prefixRx.matcher(n);
    if (m.find()) n = n.substring(m.end());
    return prefix + "_" + n.replaceAll("[\\s./\\\\]+", "_").replaceAll("^_+|_+$", "");
  }

  /** 3D-CAD rows: one per face name (NamedFaces) and one per body for its default face name, which the faces without
   *  a name take, also after later CAD changes. taken gets the names in use on each body ("cad|<group>"). */
  void cadNameRows(List<NameRow> out, Map<String, Set<String>> taken) {
    List<star.cadmodeler.CadModel> ms = cadModels();
    String wall = prefixFor("WallBoundary");
    if (wall == null) wall = "WALL";
    for (star.cadmodeler.CadModel m : ms) {
      for (star.cadmodeler.Body b : m.getBodyManager().getBodies()) {
        String grp = (ms.size() > 1 ? nm(m) + " / " : "") + nm(b);
        Set<String> tk = taken.computeIfAbsent("cad|" + grp, k -> new HashSet<>());
        int unnamed = 0;
        String def = "";
        try {
          String r = b.getUnNamedFacesDefaultAttributeName();
          def = r == null ? "" : r.trim();
        } catch (Throwable t) { log.na("default face name of " + nm(b), t); }
        try {
          star.cadmodeler.NamedFacesManager nf = b.getNamedFacesManager();
          star.cadmodeler.UnNamedFacesDefault u = nf.getUnNamedFacesDefault();
          unnamed = u == null || !u.unNamedFacesArePresent() ? 0 : u.getFaces().size();
          for (star.cadmodeler.NamedFaces g : nf.getNamedFaces()) {
            if (g instanceof star.cadmodeler.UnNamedFacesDefault) continue;
            NameRow x = cadRow(m, g, "3D-CAD face name", nm(g), grp);
            int nfc = g.getFaces().size();
            x.state = plural(nfc, "face", "faces");
            tk.add(x.name);
            if (bcToken(x.name) == null) {
              x.issue = "no prefix";
              x.state += ". Use a prefix button or enter a name.";
              x.problem = true;
            }
            out.add(x);
          }
        } catch (Throwable t) { log.na("face names of " + nm(b), t); }
        NameRow x = cadRow(m, b, "3D-CAD default name", def, grp);
        x.base = nm(b);
        x.state = plural(unnamed, "face without a name", "faces without a name");
        if (!def.isEmpty()) tk.add(def);
        if (def.isEmpty() && unnamed > 0) {
          x.problem = true;
          if (isDefaultName(nm(b))) {
            x.issue = "default body name";
            x.state += ". Rename the body in 3D-CAD or enter a name.";
          } else {
            x.issue = "no default name";
            x.proposed = cadName(wall, nm(b));
          }
        } else if (!def.isEmpty() && bcToken(def) == null) {
          x.issue = "no prefix";
          x.problem = true;
        }
        out.add(x);
      }
    }
  }

  NameRow cadRow(star.cadmodeler.CadModel m, Object o, String kind, String name, String grp) {
    NameRow x = new NameRow();
    x.o = o;
    x.owner = m;
    x.kind = kind;
    x.name = name;
    x.group = grp;
    x.path = grp + " / " + (name.isEmpty() ? "default face name" : name);
    x.cat = CAT_CAD;
    x.state = "ok";
    return x;
  }

  /** Sets a 3D-CAD name: the default face name of a body, or a new name for the faces of a face name. */
  boolean cadApply(NameRow x, String nn) {
    final star.cadmodeler.CadModel m = (star.cadmodeler.CadModel) x.owner;
    try {
      if (x.o instanceof star.cadmodeler.Body) {
        final star.cadmodeler.Body b = (star.cadmodeler.Body) x.o;
        cadChange(m, () -> b.setUnNamedFacesDefaultAttributeName(nn));
      } else {
        final List<star.cadmodeler.Face> fs = new ArrayList<>(((star.cadmodeler.NamedFaces) x.o).getFaces());
        cadChange(m, () -> m.setFaceNameAttributes(fs, nn));
      }
      log.line("  3D-CAD " + x.path + " -> " + nn);
      return true;
    } catch (Throwable t) {
      log.na("3D-CAD name " + x.path, t);
      return false;
    }
  }

  /** After 3D-CAD names change: updates the 3D-CAD parts that are not assigned to a region, so their part surfaces
   *  take the names. Parts assigned to a region are left to the user, because their boundaries may change. */
  String cadPartsNote() {
    List<GeometryPart> parts = new ArrayList<>();
    try {
      for (Object p : sim.get(SimulationPartManager.class).getParts()) if (p instanceof star.cadmodeler.SolidModelPart) parts.add((GeometryPart) p);
    } catch (Throwable t) { log.na("3D-CAD parts", t); }
    if (parts.isEmpty()) return " New parts take the names.";
    Set<Object> assigned = new HashSet<>();
    try { for (Region r : sim.getRegionManager().getRegions()) assigned.addAll(r.getPartGroup().getObjects()); }
    catch (Throwable t) { log.na("parts of the regions", t); }
    List<GeometryPart> free = new ArrayList<>();
    int inRegion = 0;
    for (GeometryPart p : parts) if (assigned.contains(p)) inRegion++; else free.add(p);
    String note = "";
    if (!free.isEmpty()) {
      try {
        sim.get(SimulationPartManager.class).updateParts(free);
        note = " " + plural(free.size(), "part", "parts") + " updated.";
      } catch (Throwable t) {
        log.na("part update", t);
        note = " Update the parts in STAR-CCM+ to take the names.";
      }
    }
    if (inRegion > 0) note += " " + plural(inRegion, "part is", "parts are") + " assigned to regions. Update them in STAR-CCM+ and check the boundaries.";
    return note;
  }

  /** Warnings for Unite features with Transfer face names off, which lose the face names. */
  List<String> cadWarnings() {
    List<String> out = new ArrayList<>();
    for (star.cadmodeler.CadModel m : cadModels()) {
      Object fs = Reflect.tryCall(m.getFeatureManager(), "getObjects");
      if (!(fs instanceof Collection)) continue;
      for (Object f : (Collection<?>) fs) {
        if (f instanceof star.cadmodeler.UniteBodiesFeature && !((star.cadmodeler.UniteBodiesFeature) f).isTransferFaceNames()) {
          out.add(nm(m) + " / " + nm(f) + ": Transfer face names is off. Face names given before it are lost.");
        }
      }
    }
    return out;
  }

  /** Runs a 3D-CAD change. If STAR-CCM+ refuses it outside 3D-CAD, it runs again inside an edit of the model. */
  void cadChange(star.cadmodeler.CadModel m, Runnable r) {
    try {
      r.run();
    } catch (RuntimeException first) {
      star.cadmodeler.SolidModelManager smm = sim.get(star.cadmodeler.SolidModelManager.class);
      if (smm.isEditing()) throw first;
      smm.editCadModel(m);
      try {
        r.run();
      } finally {
        smm.endEditCadModel(m);
      }
      log.line("  3D-CAD: changed inside an edit of " + nm(m) + " (" + reason(first) + ")");
    }
  }

  /** Writes the 3D-CAD rows and warnings to the log (batch action cadnames). */
  void logCad() {
    List<NameRow> rows = new ArrayList<>();
    cadNameRows(rows, new HashMap<>());
    if (rows.isEmpty()) log.line("3D-CAD: no 3D-CAD body");
    for (NameRow x : rows) {
      log.line("3D-CAD " + x.path + ": " + x.state + (x.issue.isEmpty() ? "" : " [" + x.issue + "]")
          + (x.proposed.isEmpty() ? "" : " -> " + x.proposed));
    }
    for (String w : cadWarnings()) log.line("3D-CAD warning: " + w);
  }

  // =====================================================================================================
  // Standard reports
  // =====================================================================================================

  /** Defaults for config/standard_reports.csv, columns as in STD_COLS. Each group gets one plot.
   *  field is a field function, or the formula of an expression report.
   *  surfaces are surface prefixes joined by '+', or REGIONS.
   *  condition is empty, energy, unsteady or "needs <report> ...".
   *  mean (optional) "last <n>" adds a report <name>_mean, the mean of the monitor over the last n samples.
   *  options (optional, words): debug = not ticked by default, the group can be removed as a set;
   *  location = x, y, z of the extreme cell as collocated values of a maximum or minimum report;
   *  plot=<name> = the report goes in the plot "<group title> <name>" instead of the plot of the group;
   *  log = that plot has a logarithmic y axis.
   *  A report on REGIONS is made on the regions where its field exists, one report per continuum when there are
   *  several (name <name>_<continuum>). */
  static final String[] STD_COLS = {"name", "group", "type", "field", "surfaces", "condition", "meaning", "mean", "options"};

  static final String[][] STANDARD_REPORTS = {
      {"r_mdot_in", "massBalance", "mass flow", "", "IN", "", "mass flow entering (IN_ surfaces)"},
      {"r_mdot_out", "massBalance", "mass flow", "", "OUT+OPEN", "", "mass flow leaving (OUT_ and OPEN_)"},
      {"r_mdot_net", "massBalance", "mass flow", "", "IN+OUT+OPEN", "", "net mass flow: tends to 0 when mass is conserved"},
      {"r_mdot_imbalance_pct", "massBalance", "expression", "abs(${r_mdot_net}) / abs(${r_mdot_in}) * 100", "", "needs r_mdot_net r_mdot_in", "mass imbalance in % of the inflow (converged: below 0.1)", "", "plot=%"},
      {"r_p_in_avg", "pressure", "area average", "Pressure", "IN", "", "inlet static pressure (area average)"},
      {"r_p_out_avg", "pressure", "area average", "Pressure", "OUT", "", "outlet static pressure (area average)"},
      {"r_p0_in_avg", "pressure", "area average", "TotalPressure", "IN", "", "inlet total pressure (area average)"},
      {"r_dp_static", "pressure", "expression", "${r_p_in_avg} - ${r_p_out_avg}", "", "needs r_p_in_avg r_p_out_avg", "static pressure drop, inlet - outlet"},
      {"r_T_in_mfavg", "temperature", "mass-flow average", "Temperature", "IN", "energy", "inlet temperature (mass-flow average)"},
      {"r_T_out_mfavg", "temperature", "mass-flow average", "Temperature", "OUT+OPEN", "energy", "outlet temperature (mass-flow average)", "last 500"},
      {"r_T_wall_max", "temperature", "maximum", "Temperature", "WALL+IF", "energy", "hottest wall temperature"},
      {"r_Q_wall", "heat", "heat flow", "", "WALL+IF", "energy", "heat flow through the walls", "last 500"},
      {"r_yplus_wall_max", "yplus", "maximum", "WallYplus", "WALL+IF", "", "maximum wall y+"},
      {"r_yplus_wall_avg", "yplus", "area average", "WallYplus", "WALL+IF", "", "average wall y+"},
      {"r_Co_max", "courant", "maximum", "CourantNumber", "REGIONS", "unsteady", "maximum convective Courant number"},
      {"r_div_U_max", "divergence", "maximum", "Velocity:magnitude", "REGIONS", "", "maximum velocity and its location: jets in bad cells, narrow gaps", "", "debug location plot=velocity"},
      {"r_div_p_min", "divergence", "minimum", "Pressure", "REGIONS", "", "minimum pressure and its location: unphysical low-pressure pockets", "", "debug location plot=pressure"},
      {"r_div_p_max", "divergence", "maximum", "Pressure", "REGIONS", "", "maximum pressure and its location: spikes, checkerboarding, blocked flow paths", "", "debug location plot=pressure"},
      {"r_div_p_abs_min", "divergence", "minimum", "AbsolutePressure", "REGIONS", "", "minimum absolute pressure and its location: near 0 before the equation of state fails", "", "debug location plot=pressure"},
      {"r_div_T_max", "divergence", "maximum", "Temperature", "REGIONS", "energy", "maximum temperature and its location: cells at the upper temperature limit", "", "debug location plot=temperature"},
      {"r_div_T_min", "divergence", "minimum", "Temperature", "REGIONS", "energy", "minimum temperature and its location: cells at the lower temperature limit", "", "debug location plot=temperature"},
      {"r_div_mut_ratio_max", "divergence", "maximum", "TurbulentViscosityRatio", "REGIONS", "", "maximum turbulent viscosity ratio and its location: turbulence model blow-up", "", "debug location plot=ratios log"},
      {"r_div_Co_max", "divergence", "maximum", "CourantNumber", "REGIONS", "", "maximum Courant number and its location: cells over the stability limit", "", "debug location plot=ratios log"},
      {"r_div_p_out_min", "divergence", "minimum", "Pressure", "OUT+OPEN", "", "minimum pressure on outlets and openings and its location: backflow", "", "debug location plot=pressure"}};

  /** Value of an option word key=value of a standard report, or null. */
  static String optVal(String[] r, String key) {
    if (r.length <= 8 || r[8] == null) return null;
    for (String w : r[8].trim().split("\\s+")) if (w.startsWith(key + "=")) return w.substring(key.length() + 1);
    return null;
  }

  /** True when the options column of a standard report holds the word. */
  static boolean hasOpt(String[] r, String word) {
    return r.length > 8 && r[8] != null && Arrays.asList(r[8].trim().toLowerCase(Locale.ROOT).split("\\s+")).contains(word);
  }

  /** Report types by their plain name (a full class name works too). */
  static String reportClass(String type) {
    switch (type.trim().toLowerCase(Locale.ROOT)) {
      case "mass flow": return "star.flow.MassFlowReport";
      case "area average": return "star.base.report.AreaAverageReport";
      case "mass-flow average": return "star.flow.MassFlowAverageReport";
      case "maximum": return "star.base.report.MaxReport";
      case "minimum": return "star.base.report.MinReport";
      case "heat flow": return "star.energy.HeatTransferReport";
      case "expression": return "star.base.report.ExpressionReport";
      default: return type.trim();
    }
  }

  /** Plot name of a standard report group, e.g. "Mass balance", "Walls y+". */
  static String plotName(String g) {
    return groupTitle(g).replace(": ", " ");
  }

  static String groupTitle(String g) {
    switch (g) {
      case "massBalance": return "Mass balance";
      case "pressure": return "Pressure";
      case "temperature": return "Temperature";
      case "heat": return "Walls: heat";
      case "yplus": return "Walls: y+";
      case "courant": return "Unsteady";
      case "divergence": return "Divergence";
      default: return g;
    }
  }

  /** A standard report with its definition and target objects. why is the reason it cannot be made, or null. */
  static final class StdReport {
    String[] def;
    List<Object> target = new ArrayList<>();
    List<Object> deflt;   // surfaces found from the surface names
    String why;
    boolean on;
    boolean present;      // already in the simulation
    boolean empty;        // in the simulation with no objects
    boolean putBack;      // turned off by an empty surface list, on again when a surface is selected
    Object existing;      // the report in the simulation; Create adds the new surfaces to it
    int added;            // surfaces it does not have yet
    final List<Cont> conts = new ArrayList<>();      // REGIONS: the continua where the field exists
    final List<String[]> regionRows = new ArrayList<>();   // REGIONS: {continuum, summary, region, reason or ""}
    boolean perCont;      // one report per continuum (more than one continuum)
    int allRegions;

    /** Names of the reports it makes, with the continua of each (null for all its regions). */
    List<String> names() {
      List<String> out = new ArrayList<>();
      if (perCont) for (Cont k : conts) out.add(def[0] + "_" + k.token);
      else out.add(def[0]);
      return out;
    }
  }

  /** The surfaces a report is computed on (empty if not readable). */
  static List<Object> partsOf(Object report) {
    try {
      Object objs = Reflect.invoke(Reflect.invoke(report, "getParts"), "getObjects");
      return objs instanceof Collection ? new ArrayList<Object>((Collection<?>) objs) : new ArrayList<>();
    } catch (Throwable t) {
      return new ArrayList<>();
    }
  }

  /** The standard reports for this simulation, with their surfaces and the reason when one cannot be made.
   *  A report that exists is present, or an update when surfaces with its prefixes were added since. */
  List<StdReport> stdPlan() {
    loadPrefixes();
    Map<String, List<Boundary>> bc = boundariesByToken();
    List<Object> regions = new ArrayList<>(sim.getRegionManager().getRegions());
    Set<String> existing = new HashSet<>();
    Map<String, Object> existingObj = new HashMap<>();
    for (Object r : sim.getReportManager().getObjects()) { existing.add(nm(r)); existingObj.put(nm(r), r); }
    boolean unsteady = unsteadySolver() != null;
    boolean energy = fieldFunction("Temperature") != null;
    List<Cont> conts = continua();
    List<StdReport> all = new ArrayList<>();
    Set<String> possible = new HashSet<>(existing);
    for (String[] r : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) {
      if (r[0] == null || r[0].trim().isEmpty()) continue;
      for (int k = 0; k < r.length; k++) r[k] = r[k] == null ? "" : r[k].trim();
      StdReport x = new StdReport();
      x.def = r;
      boolean expr = r[2].equalsIgnoreCase("expression");
      String need = fieldNeeds(r[3]);
      if (r[4].equals("REGIONS")) {   // the regions where the field exists, by continuum
        x.allRegions = regions.size();
        for (Cont k : conts) {
          String no = k.lacks(need);
          for (Object g : k.regions) x.regionRows.add(new String[] {k.name, k.summary(), nm(g), no == null ? "" : no});
          if (no == null) { x.conts.add(k); x.target.addAll(k.regions); }
        }
        if (conts.isEmpty()) x.target.addAll(regions);
        x.perCont = x.conts.size() > 1;
      }
      else if (!r[4].isEmpty()) for (String t : r[4].split("\\+")) x.target.addAll(bc.getOrDefault(t, Collections.emptyList()));
      boolean splitDone = x.perCont;
      for (String n0 : x.names()) splitDone &= existing.contains(n0);
      if (existing.contains(r[0]) || splitDone) {   // exists (one report, or one per continuum); new surfaces with its prefixes can be added
        x.why = "already in the simulation";
        x.present = true;
      }
      if (existing.contains(r[0])) {
        if (!expr && !r[4].equals("REGIONS") && !r[4].isEmpty()) {
          List<Object> have = partsOf(existingObj.get(r[0]));
          Set<Object> union = new LinkedHashSet<>(have);
          union.addAll(x.target);
          x.added = union.size() - have.size();
          x.empty = have.isEmpty();
          if (x.added > 0) {   // also an empty report: Update puts the team's surfaces back
            x.existing = existingObj.get(r[0]);
            x.target = new ArrayList<>(union);
            x.why = null;
            x.present = false;
          }
        }
      }
      else if (x.present) { /* one report per continuum, all made */ }
      else if (!expr && x.target.isEmpty() && r[4].equals("REGIONS")) x.why = need.equals("energy") ? "no region with energy" : need.equals("turbulence")
          ? "no turbulent region" : need.equals("fluid") ? "no fluid region" : "no region";
      else if (!expr && x.target.isEmpty()) x.why = "no " + r[4].replace("+", "_ or ") + "_ surface";
      else if (r[5].equals("energy") && !energy) x.why = "no energy model";
      else if (r[5].equals("unsteady") && !unsteady) x.why = "steady simulation";
      else if (!expr && !r[3].isEmpty() && objField(r[3]) == null) x.why = r[3].replace(":magnitude", " magnitude") + " not available";
      else if (Reflect.cls(reportClass(r[2])) == null) x.why = "report type not available";
      if (x.why == null && r[0].equals("r_mdot_net") && (bc.getOrDefault("IN", Collections.emptyList()).isEmpty()
          || (bc.getOrDefault("OUT", Collections.emptyList()).isEmpty() && bc.getOrDefault("OPEN", Collections.emptyList()).isEmpty()))) {
        x.why = "needs IN_ and OUT_ or OPEN_ surfaces";
      }
      if (x.why == null && r[5].startsWith("needs ")) {
        for (String n : r[5].substring(6).trim().split("\\s+")) if (!possible.contains(n)) x.why = "needs " + n;
      }
      x.on = x.why == null && !hasOpt(r, "debug");
      if (x.why == null) possible.add(r[0]);
      all.add(x);
    }
    return all;
  }

  /** Creates the ticked standard reports with a monitor each and one plot per group, and adds the new surfaces
   *  to the reports marked update. Existing objects are not replaced. Returns a one-line outcome. */
  String stdApply(List<StdReport> all) {
    Set<String> existing = new HashSet<>();
    for (Object r : sim.getReportManager().getObjects()) existing.add(nm(r));
    Map<String, List<Object>> groups = new LinkedHashMap<>();   // group -> reports, for the folders
    List<Object[]> curves = new ArrayList<>();                   // {report, plot key, continuum name or ""}
    Set<String> made = new LinkedHashSet<>(existing);
    Map<String, String[]> defs = new HashMap<>();
    int n = 0, upd = 0;
    for (StdReport x : all) {
      if (!x.on || x.why != null) continue;
      String[] r = x.def;
      defs.put(r[0], r);
      if (x.existing != null) {
        try {
          Reflect.invoke(Reflect.invoke(x.existing, "getParts"), "setObjects", new NeoObjectVector(x.target.toArray()));
          upd++;
          log.line(String.format("  updated %-22s +%d surface(s), %d in all", r[0], x.added, x.target.size()));
        } catch (Throwable t) {
          log.na("update of " + r[0], t);
        }
        continue;
      }
      if (r[5].startsWith("needs ")) {
        boolean ok = true;
        for (String q : r[5].substring(6).trim().split("\\s+")) ok &= made.contains(q);
        if (!ok) { log.line("  " + r[0] + ": skipped (the reports it uses were not created)"); continue; }
      }
      String pv = optVal(r, "plot");
      String plotKey = r[1].isEmpty() ? "" : pv == null ? r[1] : r[1] + "/" + pv;
      List<Object[]> todo = new ArrayList<>();   // {name, objects, continuum name or ""}
      if (x.perCont) for (Cont k : x.conts) todo.add(new Object[] {r[0] + "_" + k.token, k.regions, k.name});
      else todo.add(new Object[] {r[0], x.target, ""});
      for (Object[] t : todo) {
        String name = (String) t[0];
        if (existing.contains(name)) continue;
        try {
          Object report = Reflect.invoke(sim.getReportManager(), "createReport", Reflect.cls(reportClass(r[2])));
          ((NamedObject) report).setPresentationName(name);
          if (r[2].equalsIgnoreCase("expression")) {
            Reflect.invoke(report, "setDefinition", r[3]);
          } else {
            if (!r[3].isEmpty()) Reflect.invoke(report, "setFieldFunction", objField(r[3]));
            Reflect.invoke(Reflect.invoke(report, "getParts"), "setObjects", new NeoObjectVector(((List<?>) t[1]).toArray()));
            if (hasOpt(r, "location")) setLocation(report);
          }
          made.add(name);
          defs.put(name, r);
          n++;
          log.line(String.format("  created %-22s %s", name, r[6]));
          if (!r[1].isEmpty()) {
            groups.computeIfAbsent(r[1], k -> new ArrayList<>()).add(report);
            curves.add(new Object[] {report, plotKey, t[2]});
          }
        } catch (Throwable e) {
          log.na("report " + name, e);
        }
      }
      made.add(r[0]);
    }
    // plots: one per group, or per plot=<name>; a plot over 6 curves with several continua is split by continuum
    Map<String, Set<String>> contsOf = new HashMap<>();
    Map<String, Integer> count = new HashMap<>();
    for (Object[] c : curves) {
      count.merge((String) c[1], 1, Integer::sum);
      if (!((String) c[2]).isEmpty()) contsOf.computeIfAbsent((String) c[1], k -> new HashSet<>()).add((String) c[2]);
    }
    Map<String, List<Object>> plotReps = new LinkedHashMap<>();
    for (Object[] c : curves) {
      String k = (String) c[1];
      boolean split = count.get(k) > 6 && contsOf.getOrDefault(k, Collections.emptySet()).size() > 1;
      plotReps.computeIfAbsent(split && !((String) c[2]).isEmpty() ? k + "|" + c[2] : k, q -> new ArrayList<>()).add(c[0]);
    }
    List<Object> plots = new ArrayList<>();
    Map<String, List<Object>> ownPlots = new LinkedHashMap<>();   // plots of plot=<name>, in a folder of their group
    Map<String, List<Object>> groupMons = new LinkedHashMap<>(), plotGroup = new LinkedHashMap<>();
    int means = 0;
    for (Map.Entry<String, List<Object>> pr : plotReps.entrySet()) {
      String key = pr.getKey(), cont = key.contains("|") ? key.substring(key.indexOf('|') + 1) : "";
      String base = key.contains("|") ? key.substring(0, key.indexOf('|')) : key;
      String group = base.contains("/") ? base.substring(0, base.indexOf('/')) : base, pv = base.contains("/") ? base.substring(base.indexOf('/') + 1) : null;
      String title = (pv == null ? plotName(group) : groupTitle(group) + " " + pv) + (cont.isEmpty() ? "" : " \u00B7 " + cont);
      Object[] mp = monitorsAndPlot(pr.getValue(), title, pv == null ? "pl_" + group : null);
      List<Object> extra = new ArrayList<>();
      boolean log10 = false;
      for (Object m : (List<?>) mp[0]) {
        String[] d;
        try { d = defs.get(nm(((ReportMonitor) m).getReport())); } catch (Throwable t) { d = null; }
        if (d == null) continue;
        log10 |= hasOpt(d, "log");
        String rn = nm(((ReportMonitor) m).getReport());
        if (d.length > 7 && d[7] != null && !d[7].trim().isEmpty()) {
          Object mean = meanReport(m, rn, d[7].trim());
          if (mean != null) { extra.add(mean); means++; }
        }
      }
      groups.get(group).addAll(extra);
      groupMons.computeIfAbsent(group, q -> new ArrayList<>()).addAll((List<?>) mp[0]);
      if (mp[1] != null && log10) logAxis(mp[1]);
      if (mp[1] != null) {
        if (pv == null) plots.add(mp[1]);
        else ownPlots.computeIfAbsent(groupTitle(group), q -> new ArrayList<>()).add(mp[1]);
        plotGroup.computeIfAbsent(group, q -> new ArrayList<>()).add(mp[1]);
      }
    }
    // reports, monitors and plots in the same folders: Predefined / <group>, as in the Reports window
    for (Map.Entry<String, List<Object>> g : groups.entrySet()) {
      toFolder(sim.getReportManager(), stdFolder(g.getKey()), g.getValue());
      toFolder(sim.getMonitorManager(), stdFolder(g.getKey()), groupMons.getOrDefault(g.getKey(), Collections.emptyList()));
    }
    for (Map.Entry<String, List<Object>> g : ownPlots.entrySet()) plots.addAll(g.getValue());
    for (Map.Entry<String, List<Object>> g : plotGroup.entrySet()) toFolder(sim.getPlotManager(), stdFolder(g.getKey()), g.getValue());
    String out = n > 0 ? plural(n, "report", "reports") + " with monitors and " + plural(plots.size(), "plot", "plots") + " created" : "";
    if (upd > 0) out += (out.isEmpty() ? "" : ", ") + plural(upd, "report", "reports") + " updated";
    if (means > 0) out += ", " + plural(means, "mean report", "mean reports");
    return (out.isEmpty() ? "Nothing created" : Ui.cap(out)) + ".";
  }

  /** Adds the x, y, z components of Position as collocated field functions of a maximum or minimum report.
   *  The values at the extreme cell are written to the Output window with the report value. */
  void setLocation(Object report) {
    try {
      FieldFunction pos = (FieldFunction) fieldFunction("Position");
      if (pos == null) { log.line("  " + nm(report) + ": no Position field function, location not set"); return; }
      java.util.Vector<FieldFunction> xyz = new java.util.Vector<>();   // accepted as List (21.04) and Vector (2402)
      for (int i = 0; i < 3; i++) xyz.add(pos.getComponentFunction(i));
      Reflect.invoke(report, "setCollocatedFieldFunctions", xyz);
    } catch (Throwable t) {
      log.na("location of " + nm(report), t);
    }
  }

  /** Logarithmic y axis on a monitor plot. */
  void logAxis(Object plot) {
    try {
      Object xAxis = Reflect.tryCall(plot, "getXAxis");   // iterations or time stay linear
      for (Object a : (Collection<?>) Reflect.invoke(Reflect.invoke(plot, "getAxisManager"), "getAxes")) {
        if (a != xAxis) Reflect.invoke(a, "setLogarithmic", true);
      }
    } catch (Throwable t) {
      log.na("log axis of " + nm(plot), t);
    }
  }

  /** Groups of the standard reports marked debug, in config order. */
  List<String> debugSets() {
    Set<String> out = new LinkedHashSet<>();
    for (String[] r : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) {
      if (r[0] != null && !r[0].trim().isEmpty() && hasOpt(r, "debug") && r[1] != null) out.add(r[1].trim());
    }
    return new ArrayList<>(out);
  }

  /** The reports in the simulation of a standard report row: the report, its reports per continuum and its means. */
  List<Object> rowReports(String name) {
    Set<String> names = new HashSet<>();   // the report, one per continuum, and the mean of each
    names.add(name);
    for (Cont k : continua()) names.add(name + "_" + k.token);
    for (String n : new ArrayList<>(names)) names.add(n + "_mean");
    List<Object> out = new ArrayList<>();
    for (Object o : sim.getReportManager().getObjects()) if (names.contains(nm(o))) out.add(o);
    return out;
  }

  /** The reports of a group of standard reports that are in the simulation. */
  List<Object> setReports(String group) {
    Set<Object> out = new LinkedHashSet<>();
    for (String[] r : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) {
      if (r[0] != null && group.equals(r[1] == null ? "" : r[1].trim())) out.addAll(rowReports(r[0].trim()));
    }
    return new ArrayList<>(out);
  }

  /** Reports that use one of the reports to delete and are not deleted with them: formulas with ${name} and mean
   *  reports of their monitors. Each entry: {used report, user name}. */
  List<Object[]> usersOf(List<Object> going) {
    List<Object[]> out = new ArrayList<>();
    Set<Object> g = Collections.newSetFromMap(new IdentityHashMap<>());
    g.addAll(going);
    for (Object o : sim.getReportManager().getObjects()) {
      if (g.contains(o)) continue;
      Object def = Reflect.tryCall(o, "getDefinition");
      Object mon = Reflect.tryCall(o, "getMonitor");
      Object of = mon == null ? null : Reflect.tryCall(mon, "getReport");
      for (Object r : going) {
        if ((def instanceof String && ((String) def).contains("${" + nm(r) + "}")) || of == r) out.add(new Object[] {r, nm(o)});
      }
    }
    return out;
  }

  /** Reports of a delete in Predefined: the reports less those used by others. */
  List<Object> deletable(List<Object> reps) {
    List<Object> keep = new ArrayList<>(reps);
    for (Object[] u : usersOf(reps)) keep.remove(u[0]);
    return keep;
  }

  /** Deletes the reports of a group of standard reports (or of one row when row is set) with their monitors and
   *  stopping criteria; reports used by others are kept. Then the plots of the group left without curves and the
   *  empty folders of the group. Cannot be undone. */
  String removeSet(String group, String row) {
    List<Object> all = row == null ? setReports(group) : rowReports(row);
    if (all.isEmpty()) return "No report of " + (row == null ? "the group " + groupTitle(group) : row) + " in the simulation.";
    List<Object> reps = deletable(all);
    String out = reps.isEmpty() ? "" : deleteReports(reps);
    if (reps.size() < all.size()) out += (out.isEmpty() ? "" : " ") + plural(all.size() - reps.size(), "report", "reports") + " kept: used by other reports.";
    List<Object> plots = new ArrayList<>();
    for (Object p : sim.getPlotManager().getObjects()) {
      String pn = nm(p);
      boolean mine = pn.equals(plotName(group)) || pn.equals("pl_" + group) || pn.startsWith(groupTitle(group) + " ");
      if (p instanceof MonitorPlot && mine && ((MonitorPlot) p).getObjects().isEmpty()) plots.add(p);
    }
    if (!plots.isEmpty()) out += " " + deletePlots(plots);
    for (Object m : new Object[] {sim.getReportManager(), sim.getMonitorManager(), sim.getPlotManager()}) {
      try {
        star.base.neo.ClientServerObjectGroupManager gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(m, "getGroupsManager");
        for (Object g : new ArrayList<Object>(gm.getObjects())) {   // Predefined / <group>, then Predefined when empty
          if (!"Predefined".equals(nm(g)) || !(g instanceof star.base.neo.ClientServerObjectGroup)) continue;
          star.base.neo.ClientServerObjectGroupManager sub = ((star.base.neo.ClientServerObjectGroup) g).getGroupsManager();
          for (Object g2 : new ArrayList<Object>(sub.getObjects())) if (groupTitle(group).equals(nm(g2)) && emptyFolder(g2)) dropFolder(sub, g2);
          if (emptyFolder(g)) dropFolder(gm, g);
        }
        for (Object g : new ArrayList<Object>(gm.getObjects())) if (groupTitle(group).equals(nm(g)) && emptyFolder(g)) dropFolder(gm, g);
      } catch (Throwable t) {
        log.na("folder " + groupTitle(group), t);
      }
    }
    return out;
  }

  /** Removes a folder of the tree (path "A/B") and its sub-folders when they are left empty. Returns "" or a note. */
  String pruneFolder(Object manager, String path) {
    try {
      star.base.neo.ClientServerObjectGroupManager at = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(manager, "getGroupsManager");
      Object f = null;
      star.base.neo.ClientServerObjectGroupManager parent = at;
      for (String part : path.split("/")) {
        f = null;
        for (Object g : at.getObjects()) if (part.equals(nm(g).replace("/", "∕")) && g instanceof star.base.neo.ClientServerObjectGroup) f = g;
        if (f == null) return "";
        parent = at;
        at = ((star.base.neo.ClientServerObjectGroup) f).getGroupsManager();
      }
      prune(parent, f);
      return "";
    } catch (Throwable t) {
      log.na("folder " + path, t);
      return "";
    }
  }

  private void prune(star.base.neo.ClientServerObjectGroupManager parent, Object f) throws Exception {
    star.base.neo.ClientServerObjectGroupManager sub = ((star.base.neo.ClientServerObjectGroup) f).getGroupsManager();
    for (Object g : new ArrayList<Object>(sub.getObjects())) if (g instanceof star.base.neo.ClientServerObjectGroup) prune(sub, g);
    if (emptyFolder(f)) dropFolder(parent, f);
  }

  /** A folder of the tree with no object and no sub-folder. */
  static boolean emptyFolder(Object g) {
    if (!(g instanceof star.base.neo.ClientServerObjectGroup)) return false;
    star.base.neo.ClientServerObjectGroup f = (star.base.neo.ClientServerObjectGroup) g;
    return f.getObjects().isEmpty() && f.getGroupsManager().getObjects().isEmpty();
  }

  /** Removes an empty folder: Ungroup as in the tree (its own groups manager), else removeObjects on the parent. */
  void dropFolder(star.base.neo.ClientServerObjectGroupManager gm, Object g) throws Exception {
    try { ((star.base.neo.ClientServerObjectGroup) g).getGroupsManager().unGroupObjects(); } catch (Throwable t) { /* not available */ }
    if (gm.getObjects().contains(g)) Reflect.invoke(gm, "removeObjects", (Object) new star.base.neo.ClientServerObject[] {(star.base.neo.ClientServerObject) g});
  }

  /** Removes the folder at path when it is empty, then its parent folders while they are empty. */
  void pruneUp(Object manager, String path) {
    try {
      star.base.neo.ClientServerObjectGroupManager top = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(manager, "getGroupsManager");
      for (String p = path; !p.isEmpty(); p = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : "") {
        star.base.neo.ClientServerObjectGroupManager at = top;
        Object f = null;
        star.base.neo.ClientServerObjectGroupManager parent = top;
        for (String part : p.split("/")) {
          f = null;
          for (Object g : at.getObjects()) if (part.equals(nm(g).replace("/", "∕")) && g instanceof star.base.neo.ClientServerObjectGroup) f = g;
          if (f == null) break;
          parent = at;
          at = ((star.base.neo.ClientServerObjectGroup) f).getGroupsManager();
        }
        if (f == null || !emptyFolder(f)) return;
        dropFolder(parent, f);
        log.line("  removed empty folder " + p + " (" + nm(manager) + ")");
      }
    } catch (Throwable t) {
      log.na("empty folder " + path, t);
    }
  }

  /** Folders of objects before they are deleted, for pruneUp afterwards: {manager, path}. */
  List<Object[]> foldersOf(Object manager, List<?> objs) {
    List<Object[]> out = new ArrayList<>();
    try {
      star.base.neo.ClientServerObjectGroupManager gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(manager, "getGroupsManager");
      for (Object o : objs) {
        String p = folderPath(gm, o);
        if (!p.isEmpty()) out.add(new Object[] {manager, p});
      }
    } catch (Throwable t) { /* no folders */ }
    return out;
  }

  void pruneAll(List<Object[]> folders) {
    folders.sort((a, b) -> ((String) b[1]).length() - ((String) a[1]).length());   // deepest first
    Set<String> done = new HashSet<>();
    for (Object[] f : folders) if (done.add(nm(f[0]) + "|" + f[1])) pruneUp(f[0], (String) f[1]);
  }

  /** After an action of the Reports window: closes the windows of the plots it made (STAR-CCM+ 2310 opens each new
   *  plot) and folds back the tree nodes it expanded. Worker thread. */
  void settleGui(Set<Object> plotsBefore, Set<String> treeBefore) {
    if (!gui) return;
    final List<Object> made = new ArrayList<>();
    try { for (Object p : sim.getPlotManager().getObjects()) if (!plotsBefore.contains(p)) made.add(p); } catch (Throwable t) { /* none */ }
    if (made.isEmpty() && treeBefore == null) return;
    Thread t = new Thread(() -> {
      for (int ms : new int[] {500, 1000, 1500}) {   // the windows open shortly after the macro call returns
        try { Thread.sleep(ms); } catch (InterruptedException e) { return; }
        for (Object p : made) closePlot(p);
        Ui.restoreTree(treeBefore);
      }
    }, "SimKit settle");
    t.setDaemon(true);
    t.start();
  }

  /** Opens the Reports window. In batch, creates the standard reports that can be made. */
  void toolStandardReports() {
    if (gui) { toolReports(); return; }
    List<StdReport> all = stdPlan();
    boolean any = false;
    for (StdReport x : all) any |= x.why == null;
    if (!any) {
      log.line("nothing to add.");
      for (StdReport x : all) log.line(String.format("  %-22s %s", x.def[0], x.why));
      return;
    }
    result(stdApply(all));
  }

  /** The Reports window. Each action runs in a worker thread and the window stays open. */
  void toolReports() {
    loadPrefixes();
    final ObjNames n = objNames();
    final List<ObjQty> qs = objQuantities(n);
    final List<ObjQty> others = objOtherFields(qs);
    final List<ObjTarget> objs = objTargets();
    final ReportsData[] d = {reportsData(n, qs, objs)};
    final List<String> done = new ArrayList<>();
    Ui.edt(() -> reportsMain(d, n, qs, others, objs, (what, rows, mode) -> {
      @SuppressWarnings("unchecked") String m = what.equals("std") ? stdApply((List<StdReport>) rows)
          : objApply((List<ObjRow>) rows, mode);
      done.add(m);
      return m;
    }, () -> reportsData(n, qs, objs), simName()));
    result(done.isEmpty() ? "Reports: nothing changed" : "Reports: " + String.join(" ", done));
    if (openNamesNext) {
      openNamesNext = false;
      toolNames(CAT_REPORTS);
    }
  }

  volatile boolean openNamesNext;   // set by "Fix in Names" in the Reports window

  /** Creates <report>_mean, the mean of the monitor over the last n samples. Returns null if not made. */
  Object meanReport(Object monitor, String report, String spec) {
    String[] w = spec.toLowerCase(Locale.ROOT).split("\\s+");
    if (w.length < 2 || !w[0].equals("last") || !w[1].matches("[0-9]+")) {
      log.line("  mean of " + report + ": '" + spec + "' not understood (last <n>)");
      return null;
    }
    try {
      StatisticsReport s = sim.getReportManager().createReport(StatisticsReport.class);
      s.setPresentationName(report + "_mean");
      s.setMonitor((PlotableMonitor) monitor);
      s.setStatisticOption(StatisticOption.Mean);
      s.setSampleFilterOption(SampleFilterOption.LastNSamples);
      ((LastNSamplesFilter) s.getSampleFilter()).setNSamples(Integer.parseInt(w[1]));
      log.line("  mean report " + report + "_mean: last " + w[1] + " samples of the monitor");
      return s;
    } catch (Throwable t) {
      log.na("mean of " + report, t);
      return null;
    }
  }

  /** The Standard page of the Reports window, built on the Swing thread. 'changed' runs when a selection changes. */
  JPanel stdPage(final List<StdReport> all, final List<Object> every, final Runnable changed,
      final java.util.function.Consumer<Object> remove) {   // remove: a group key, or a StdReport row
    final List<Object> rows = new ArrayList<>();   // group key (String) or StdReport
    final Map<String, List<StdReport>> byGroup = new LinkedHashMap<>();
    final Set<String> folded = new HashSet<>();
    for (StdReport x : all) {
      if (x.deflt == null) x.deflt = new ArrayList<>(x.target);
      byGroup.computeIfAbsent(x.def[1], k -> new ArrayList<>()).add(x);
    }
    final Runnable fillRows = () -> {
      rows.clear();
      for (Map.Entry<String, List<StdReport>> g : byGroup.entrySet()) {
        rows.add(g.getKey());
        if (!folded.contains(g.getKey())) rows.addAll(g.getValue());
      }
    };
    fillRows.run();
    // a debug set: its rows have the option debug; it can be removed as a whole
    final java.util.function.Predicate<String> isSet = g -> { for (StdReport x : byGroup.get(g)) if (hasOpt(x.def, "debug")) return true; return false; };
    final java.util.function.ToIntFunction<String> present = g -> { int n = 0; for (StdReport x : byGroup.get(g)) if (x.present) n++; return n; };
    final java.util.function.Function<StdReport, Boolean> surf = x -> x.why == null && !x.def[2].equalsIgnoreCase("expression") && !x.def[4].equals("REGIONS");
    final java.util.function.Function<StdReport, Boolean> noSurf = x -> surf.apply(x) && x.target.isEmpty();
    final java.util.function.Function<StdReport, Boolean> edited = x -> !new HashSet<>(x.target).equals(new HashSet<>(x.deflt));
    final java.util.function.Function<StdReport, Boolean> editable = x -> x.why == null && !noSurf.apply(x);
    // heading tick: 0 none, 1 some, 2 all of the reports that can be ticked; -1 when none can be ticked
    final java.util.function.ToIntFunction<String> groupState = g -> {
      int e = 0, k = 0;
      for (StdReport x : byGroup.get(g)) if (!x.present && editable.apply(x)) { e++; if (x.on) k++; }
      return e == 0 ? -1 : k == 0 ? 0 : k == e ? 2 : 1;
    };
    final java.util.function.Function<StdReport, String> detail = x -> {
      if (x.def[2].equalsIgnoreCase("expression")) return "Formula";
      if (x.def[4].equals("REGIONS")) {
        if (x.perCont) return x.conts.size() + " continua  \u00B7  " + plural(x.conts.size(), "report", "reports");
        return x.target.size() >= x.allRegions ? "All regions" : plural(x.target.size(), "region", "regions");
      }
      if (x.existing != null) return "+" + x.added + (x.added == 1 ? " surface" : " surfaces");
      int n = x.target.size();
      return n + (n == 1 ? " surface" : " surfaces") + (edited.apply(x) ? ", edited" : "");
    };
    final javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return rows.size(); }
      @Override public int getColumnCount() { return 4; }
      @Override public String getColumnName(int c) { return new String[] {"", "Report", "Description", "Status"}[c]; }
      @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int c) { return c == 0 && rows.get(r) instanceof StdReport && editable.apply((StdReport) rows.get(r)); }
      @Override public Object getValueAt(int r, int c) {
        Object o = rows.get(r);
        if (o instanceof String) {
          String g = (String) o;
          if (c == 0) return null;
          if (c == 1) return Ui.groupText(groupTitle(g), false, "", folded.contains(g));
          return c == 2 ? present.applyAsInt(g) + " of " + byGroup.get(g).size() + " in the simulation" + (isSet.test(g) ? "  \u00B7  debug set" : "") : "";
        }
        StdReport x = (StdReport) o;
        return c == 0 ? (Object) (x.why == null && x.on) : c == 1 ? x.def[0] : c == 2 ? Ui.cap(x.def[6]) : "";
      }
      @Override public void setValueAt(Object v, int r, int c) {
        StdReport x = (StdReport) rows.get(r);
        x.on = Boolean.TRUE.equals(v);
        x.putBack = false;
        fireTableRowsUpdated(r, r);
        changed.run();
      }
    };
    final JTable table = plainTable(model);
    final javax.swing.table.DefaultTableCellRenderer text = new javax.swing.table.DefaultTableCellRenderer() {
      private static final long serialVersionUID = 1L;
      @Override public java.awt.Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int r, int c) {
        super.getTableCellRendererComponent(t, v, false, false, r, c);
        Object o = rows.get(r);
        boolean head = o instanceof String;
        StdReport x = head ? null : (StdReport) o;
        boolean off = !head && x.why != null && !x.present;
        setBorder(head ? Ui.groupBorder(false, r, 8) : BorderFactory.createEmptyBorder(0, 8, 0, 8));
        setBackground(head ? Ui.GROUP_BG : t.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
        setForeground(head ? (c == 1 ? new java.awt.Color(0x2B, 0x35, 0x42) : Ui.MUTED) : off ? Ui.FAINT : c == 1 && !x.present ? java.awt.Color.BLACK : Ui.MUTED);
        setFont(t.getFont().deriveFont(Font.PLAIN));
        setToolTipText(c == 2 && !head ? Ui.cap(x.def[6]) : null);
        return this;
      }
    };
    table.setDefaultRenderer(String.class, text);
    final Ui.PillCell pill = new Ui.PillCell();
    pill.setFont(table.getFont());
    final JLabel headCell = new JLabel();
    headCell.setOpaque(true);
    headCell.setBackground(Ui.GROUP_BG);
    table.getColumnModel().getColumn(3).setCellRenderer((t, v, sel, foc, r, c) -> {
      Object o = rows.get(r);
      if (o instanceof String) { headCell.setBorder(Ui.groupBorder(false, r, 0)); return headCell; }
      StdReport x = (StdReport) o;
      pill.setBackground(t.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
      if (x.present && x.empty) return pill.set("No objects", Ui.PILL_AMBER, "edit in Existing", Ui.MUTED);
      if (x.present) return pill.set("Present", Ui.PILL_GREEN, null, null);
      if (x.why != null) return pill.set(null, null, Ui.cap(x.why), Ui.MUTED);
      if (noSurf.apply(x)) return pill.set(null, null, "No surfaces selected", Ui.AMBER);
      if (!x.on) return pill.set(null, null, detail.apply(x), Ui.MUTED);
      if (x.existing != null) return pill.set("Update", Ui.PILL_AMBER, (x.empty ? "no objects, " : "") + detail.apply(x), x.empty ? Ui.AMBER : Ui.MUTED);
      return pill.set("Create", Ui.PILL_BLUE, detail.apply(x), edited.apply(x) ? Ui.BLUE : Ui.MUTED);
    });
    final JLabel doneMark = Ui.doneCell();
    doneMark.setToolTipText("Already in the simulation.");
    final ObjSelector.Tick headTick = new ObjSelector.Tick();
    headTick.setBackground(Ui.GROUP_BG);
    final javax.swing.table.TableCellRenderer boxes = table.getDefaultRenderer(Boolean.class);
    final JLabel blank = new JLabel();
    blank.setOpaque(true);
    table.setDefaultRenderer(Boolean.class, (t, v, sel, foc, r, c) -> {
      Object o = rows.get(r);
      if (o instanceof String) {
        int st = groupState.applyAsInt((String) o);
        headTick.state = Math.max(st, 0);
        headTick.off = st < 0;
        headTick.setBorder(Ui.groupBorder(false, r, 0));
        headTick.setToolTipText(st < 0 ? null : "Tick or untick the reports of the group.");
        return headTick;
      }
      StdReport x = (StdReport) o;
      java.awt.Color bg = t.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE;
      if (x.present) { doneMark.setBackground(bg); return doneMark; }
      if (!editable.apply(x)) { blank.setBackground(bg); return blank; }
      java.awt.Component k = boxes.getTableCellRendererComponent(t, v, false, false, r, c);
      k.setBackground(bg);
      return k;
    });
    table.getColumnModel().getColumn(0).setMaxWidth(28);
    table.getColumnModel().getColumn(0).setMinWidth(28);
    table.getColumnModel().getColumn(1).setPreferredWidth(170);
    table.getColumnModel().getColumn(2).setPreferredWidth(240);
    table.getColumnModel().getColumn(3).setPreferredWidth(190);

    // ----- Right pane: surfaces of the selected report -----
    final JLabel title = new JLabel(" "), meaning = Ui.muted(" "), countLbl = Ui.muted(" "), textLbl = Ui.muted(" ");
    title.setFont(title.getFont().deriveFont(Font.BOLD, title.getFont().getSize2D() + 2f));
    final JTextField search = Ui.hintField("", "Search surfaces", 18);
    final JPanel list = new JPanel();
    list.setLayout(new javax.swing.BoxLayout(list, javax.swing.BoxLayout.Y_AXIS));
    list.setBackground(java.awt.Color.WHITE);
    final JButton dflt = Ui.link("Default"), allB = Ui.link("All"), none = Ui.link("None");
    dflt.setToolTipText("Select the surfaces that match the report's name prefixes.");
    allB.setToolTipText("Select all surfaces.");
    none.setToolTipText("Clear all surfaces.");
    final StdReport[] cur = {null};
    final JPanel regList = new JPanel();
    regList.setLayout(new javax.swing.BoxLayout(regList, javax.swing.BoxLayout.Y_AXIS));
    regList.setBackground(java.awt.Color.WHITE);
    final javax.swing.JToggleButton oneRep = Ui.chip("One report"), perRep = Ui.chip("One per continuum");
    javax.swing.ButtonGroup splitGroup = new javax.swing.ButtonGroup();
    splitGroup.add(oneRep);
    splitGroup.add(perRep);
    oneRep.setToolTipText("One report on all the regions where the field exists.");
    perRep.setToolTipText("One report per continuum, named <report>_<continuum>.");
    final JLabel makes = Ui.muted(" ");
    final JPanel splitRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    splitRow.add(oneRep);
    splitRow.add(perRep);
    // regions grouped by continuum: a tick where the field exists, else grey with the reason
    final java.util.function.Consumer<StdReport> fillRegions = x -> {
      regList.removeAll();
      String lastC = null;
      for (String[] rr : x.regionRows) {
        if (!rr[0].equals(lastC)) {
          JPanel h = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
          h.setBackground(java.awt.Color.WHITE);
          h.setBorder(BorderFactory.createEmptyBorder(lastC == null ? 2 : 10, 0, 2, 0));
          JLabel cn = new JLabel(rr[0]);
          cn.setFont(cn.getFont().deriveFont(Font.BOLD));
          h.add(cn);
          h.add(Ui.muted(rr[1]));
          h.setAlignmentX(0f);
          h.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, h.getPreferredSize().height));
          regList.add(h);
          lastC = rr[0];
        }
        boolean on = rr[3].isEmpty();
        JLabel l = new JLabel("<html>" + (on ? "\u2713&nbsp;&nbsp;" : "&nbsp;&nbsp;&nbsp;&nbsp;") + Html.esc(rr[2])
            + (on ? "" : "&nbsp;&nbsp;<font color='#9AA4B0'>" + Html.esc(rr[3]) + "</font>") + "</html>");
        l.setForeground(on ? java.awt.Color.BLACK : Ui.FAINT);
        l.setBorder(BorderFactory.createEmptyBorder(2, 22, 2, 0));
        l.setAlignmentX(0f);
        regList.add(l);
      }
      if (x.regionRows.isEmpty()) regList.add(Ui.muted("Computed on all regions."));
      splitRow.setVisible(x.conts.size() > 1 && !x.present);
      oneRep.setSelected(!x.perCont);
      perRep.setSelected(x.perCont);
      List<String> esc = new ArrayList<>();
      for (String n0 : x.names()) esc.add(Html.esc(n0));
      makes.setText(x.present ? " " : "<html>Creates " + (esc.size() > 1 ? "<br>" : "") + String.join("<br>", esc) + "</html>");
      regList.revalidate();
      regList.repaint();
    };
    final Runnable[] fill = {null};
    final java.awt.CardLayout cards = new java.awt.CardLayout();
    final JPanel body2 = new JPanel(cards);
    final Runnable refreshRow = () -> {   // updates only this row, so the selection and the right pane stay
      int i = cur[0] == null ? -1 : rows.indexOf(cur[0]);
      if (i >= 0) model.fireTableRowsUpdated(i, i);
    };
    final Runnable targetChanged = () -> {
      StdReport x = cur[0];
      if (x == null) return;
      if (x.target.isEmpty() && x.on) { x.on = false; x.putBack = true; }
      else if (!x.target.isEmpty() && x.putBack) { x.on = true; x.putBack = false; }
      countLbl.setText(x.target.size() + " of " + every.size() + " selected");
      refreshRow.run();
      changed.run();
    };
    fill[0] = () -> {
      list.removeAll();
      StdReport x = cur[0];
      if (x == null) {
        title.setText(" ");
        meaning.setText(" ");
        textLbl.setText("Select a report to see its surfaces.");
        cards.show(body2, "text");
      } else {
        title.setText(x.def[0]);
        meaning.setText("<html><div style='width:215px'>" + Html.esc(Ui.cap(x.def[6])) + "</div></html>");
        if (x.present) {
          textLbl.setText("Already in the simulation.");
          cards.show(body2, "text");
        } else if (x.why != null) {
          textLbl.setText("<html><div style='width:215px'>Cannot be created: " + Html.esc(x.why) + ".</div></html>");
          cards.show(body2, "text");
        } else if (x.def[2].equalsIgnoreCase("expression")) {
          textLbl.setText("<html><div style='width:215px'><b>Formula</b><br><tt>" + Html.esc(x.def[3]) + "</tt>"
              + (x.def[5].startsWith("needs ") ? "<br><br>Uses: " + Html.esc(x.def[5].substring(6).trim().replace(" ", ", ")) : "")
              + "<br><br>A formula report has no surfaces to select.</div></html>");
          cards.show(body2, "text");
        } else if (x.def[4].equals("REGIONS")) {
          fillRegions.accept(x);
          cards.show(body2, "regions");
        } else {
          cards.show(body2, "surf");
          String q = search.getText().trim().toLowerCase(Locale.ROOT);
          // group by type prefix, surfaces without a prefix last
          Map<String, List<Object>> groups = new LinkedHashMap<>();
          for (String t : new String[] {"IN", "OUT", "OPEN", "WALL", "SYM", "IF", ""}) groups.put(t, new ArrayList<>());
          Set<String> regions = new HashSet<>();
          for (Object b : every) {
            String n = nm(b), reg = "";
            try { reg = nm(((Boundary) b).getRegion()); } catch (Throwable t) { /* no region (offline) */ }
            regions.add(reg);
            if (!q.isEmpty() && !n.toLowerCase(Locale.ROOT).contains(q) && !reg.toLowerCase(Locale.ROOT).contains(q)) continue;
            String tok = bcToken(n);
            groups.get(tok == null ? "" : tok).add(b);
          }
          final boolean manyRegions = regions.size() > 1;
          boolean firstGroup = true;
          for (Map.Entry<String, List<Object>> g : groups.entrySet()) {
            final List<Object> members = g.getValue();
            if (members.isEmpty()) continue;
            String tok = g.getKey().isEmpty() ? null : g.getKey();
            int on = 0;
            for (Object b : members) if (x.target.contains(b)) on++;
            final javax.swing.JCheckBox gb = new javax.swing.JCheckBox("", on == members.size());
            gb.setBackground(java.awt.Color.WHITE);
            gb.setToolTipText(tok == null ? "Select or clear all other surfaces." : "Select or clear all " + tok + "_ surfaces.");
            final JLabel tag = new JLabel(tok == null ? "OTHER" : tok);
            tag.setFont(tag.getFont().deriveFont(Font.BOLD, tag.getFont().getSize2D() - 1f));
            java.awt.Color[] tc = tagColors(tok == null ? "" : tok);
            if (tok == null) tc = new java.awt.Color[] {Ui.BAND, Ui.MUTED};
            tag.setOpaque(true);
            tag.setBackground(tc[0]);
            tag.setForeground(tc[1]);
            tag.setBorder(BorderFactory.createEmptyBorder(1, 6, 1, 6));
            final JLabel gn = Ui.muted(on + " / " + members.size());
            JPanel hrow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
            hrow.setBackground(java.awt.Color.WHITE);
            hrow.setBorder(BorderFactory.createEmptyBorder(firstGroup ? 2 : 10, 0, 2, 0));
            hrow.add(gb);
            hrow.add(tag);
            hrow.add(gn);
            hrow.setAlignmentX(0f);
            hrow.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, hrow.getPreferredSize().height));
            list.add(hrow);
            firstGroup = false;
            gb.addActionListener(e -> {
              List<Object> nt = new ArrayList<>();
              for (Object o : every) {
                boolean in = members.contains(o) ? gb.isSelected() : x.target.contains(o);
                if (in) nt.add(o);
              }
              x.target.clear();
              x.target.addAll(nt);
              targetChanged.run();
              fill[0].run();
            });
            for (final Object b : members) {
              String n = nm(b), reg = "";
              try { reg = nm(((Boundary) b).getRegion()); } catch (Throwable t) { /* offline */ }
              final javax.swing.JCheckBox cb = new javax.swing.JCheckBox(n.substring(n.lastIndexOf('.') + 1), x.target.contains(b));
              cb.setBackground(java.awt.Color.WHITE);
              cb.setToolTipText(reg.isEmpty() ? n : reg + " : " + n);
              JPanel row = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
              row.setBackground(java.awt.Color.WHITE);
              row.setBorder(BorderFactory.createEmptyBorder(0, 20, 0, 0));
              row.add(cb);
              if (manyRegions && !reg.isEmpty()) row.add(Ui.muted(reg));
              row.setAlignmentX(0f);
              row.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, cb.getPreferredSize().height + 2));
              cb.addActionListener(e -> {
                if (cb.isSelected()) {   // keep the order of the model's surfaces
                  List<Object> nt = new ArrayList<>();
                  for (Object o : every) if (o == b || x.target.contains(o)) nt.add(o);
                  x.target.clear();
                  x.target.addAll(nt);
                } else {
                  x.target.remove(b);
                }
                int k = 0;
                for (Object o : members) if (x.target.contains(o)) k++;
                gb.setSelected(k == members.size());
                gn.setText(k + " / " + members.size());
                targetChanged.run();
              });
              list.add(row);
            }
          }
          if (list.getComponentCount() == 0) {
            JLabel nm0 = Ui.muted("No surface matches.");
            nm0.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
            list.add(nm0);
          }
          countLbl.setText(x.target.size() + " of " + every.size() + " selected");
        }
      }
      list.revalidate();
      list.repaint();
    };
    dflt.addActionListener(e -> { if (cur[0] != null) { cur[0].target.clear(); cur[0].target.addAll(cur[0].deflt); targetChanged.run(); fill[0].run(); } });
    allB.addActionListener(e -> { if (cur[0] != null) { cur[0].target.clear(); cur[0].target.addAll(every); targetChanged.run(); fill[0].run(); } });
    none.addActionListener(e -> { if (cur[0] != null) { cur[0].target.clear(); targetChanged.run(); fill[0].run(); } });
    search.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { fill[0].run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { fill[0].run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { fill[0].run(); }
    });
    table.getSelectionModel().addListSelectionListener(e -> {
      if (e.getValueIsAdjusting()) return;
      int r = table.getSelectedRow();
      if (r >= 0 && rows.get(r) instanceof String) {   // group rows are not selectable; move to the next report, or the previous one at the end
        int to = r + 1 < rows.size() ? r + 1 : r - 1;
        if (to >= 0) table.setRowSelectionInterval(to, to);
        return;
      }
      StdReport x = r >= 0 ? (StdReport) rows.get(r) : null;
      if (x == cur[0]) return;
      cur[0] = x;
      search.setText("");
      fill[0].run();
    });
    final Runnable heights = () -> {   // headings taller than the report rows, as in the other tabs
      for (int i = 0; i < rows.size(); i++) table.setRowHeight(i, rows.get(i) instanceof String ? Ui.GROUP_H : 24);
    };
    heights.run();
    final Object[] atPress = {null};   // the report selected when the mouse is pressed, read before the table changes it
    java.awt.event.MouseListener[] own = table.getMouseListeners();
    for (java.awt.event.MouseListener l : own) table.removeMouseListener(l);
    table.addMouseListener(new java.awt.event.MouseAdapter() {
      @Override public void mousePressed(java.awt.event.MouseEvent e) { atPress[0] = cur[0]; }
    });
    for (java.awt.event.MouseListener l : own) table.addMouseListener(l);
    final java.util.function.Consumer<Object> askRemove = o -> {
      if (o instanceof String ? present.applyAsInt((String) o) > 0 : ((StdReport) o).present) remove.accept(o);
    };
    table.addMouseListener(new java.awt.event.MouseAdapter() {
      @Override public void mousePressed(java.awt.event.MouseEvent e) { if (!menu(e)) click(e); }
      @Override public void mouseReleased(java.awt.event.MouseEvent e) { menu(e); }
      void click(java.awt.event.MouseEvent e) {
        int r = table.rowAtPoint(e.getPoint());
        if (r < 0 || !javax.swing.SwingUtilities.isLeftMouseButton(e) || !(rows.get(r) instanceof String)) return;
        String g = (String) rows.get(r);
        Object keep = atPress[0];   // the table moves the selection off a heading to the next row: put it back
        if (table.columnAtPoint(e.getPoint()) == 0) {   // the box ticks the group, the rest of the heading folds it
          int st = groupState.applyAsInt(g);
          if (st < 0) return;
          for (StdReport x : byGroup.get(g)) if (!x.present && editable.apply(x)) { x.on = st != 2; x.putBack = false; }
          model.fireTableDataChanged();
          changed.run();
        } else {
          if (!folded.remove(g)) folded.add(g);
          fillRows.run();
          model.fireTableDataChanged();
        }
        heights.run();
        int i = rows.indexOf(keep);
        if (i >= 0) table.setRowSelectionInterval(i, i);
        else table.clearSelection();
      }
      boolean menu(java.awt.event.MouseEvent e) {
        if (!e.isPopupTrigger()) return false;
        int r = table.rowAtPoint(e.getPoint());
        if (r < 0) return true;
        final Object o = rows.get(r);
        if (!(o instanceof String)) table.setRowSelectionInterval(r, r);
        javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
        boolean can = o instanceof String ? present.applyAsInt((String) o) > 0 : ((StdReport) o).present;
        javax.swing.JMenuItem rm = new javax.swing.JMenuItem(o instanceof String ? "Delete all reports of " + groupTitle((String) o) + "\u2026"
            : "Delete report\u2026   Delete");
        rm.setEnabled(can);
        rm.setToolTipText(can ? null : "Not in the simulation.");
        rm.addActionListener(a -> askRemove.accept(o));
        m.add(rm);
        m.show(table, e.getX(), e.getY());
        return true;
      }
    });
    table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("DELETE"), "simkit.removeSet");
    table.getActionMap().put("simkit.removeSet", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) { if (cur[0] != null) askRemove.accept(cur[0]); }
    });
    table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("SPACE"), "simkit.toggle");
    table.getActionMap().put("simkit.toggle", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) {
        int r = table.getSelectedRow();
        if (r >= 0 && model.isCellEditable(r, 0)) model.setValueAt(!Boolean.TRUE.equals(model.getValueAt(r, 0)), r, 0);
      }
    });

    JPanel quick = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 2, 0));
    quick.add(Ui.muted("Select:"));
    quick.add(dflt);
    quick.add(allB);
    quick.add(none);
    JPanel shead = new JPanel(new BorderLayout());
    JLabel sl = new JLabel("Surfaces");
    sl.setFont(sl.getFont().deriveFont(Font.BOLD));
    shead.add(sl, BorderLayout.WEST);
    shead.add(countLbl, BorderLayout.EAST);
    JPanel stop = new JPanel();
    stop.setLayout(new javax.swing.BoxLayout(stop, javax.swing.BoxLayout.Y_AXIS));
    for (javax.swing.JComponent k : new javax.swing.JComponent[] {shead, search, quick}) {
      k.setAlignmentX(0f);
      k.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, k.getPreferredSize().height));
      stop.add(k);
      stop.add(javax.swing.Box.createVerticalStrut(4));
    }
    JPanel surfPane = new JPanel(new BorderLayout(0, 2));
    surfPane.add(stop, BorderLayout.NORTH);
    surfPane.add(plainScroll(list, 290, 200), BorderLayout.CENTER);
    JPanel textPane = new JPanel(new BorderLayout());
    textLbl.setVerticalAlignment(javax.swing.SwingConstants.TOP);
    textPane.add(textLbl, BorderLayout.NORTH);
    body2.add(surfPane, "surf");
    for (javax.swing.JToggleButton b : new javax.swing.JToggleButton[] {oneRep, perRep}) {
      b.addActionListener(e -> {
        StdReport x = cur[0];
        if (x == null) return;
        x.perCont = perRep.isSelected();
        fillRegions.accept(x);
        refreshRow.run();
        changed.run();
      });
    }
    JPanel regHead = new JPanel();
    regHead.setLayout(new javax.swing.BoxLayout(regHead, javax.swing.BoxLayout.Y_AXIS));
    JLabel rl = new JLabel("Regions");
    rl.setFont(rl.getFont().deriveFont(Font.BOLD));
    for (javax.swing.JComponent k : new javax.swing.JComponent[] {rl, splitRow, makes}) {
      k.setAlignmentX(0f);
      regHead.add(k);
      regHead.add(javax.swing.Box.createVerticalStrut(4));
    }
    JPanel regPane = new JPanel(new BorderLayout(0, 2));
    regPane.add(regHead, BorderLayout.NORTH);
    regPane.add(plainScroll(regList, 290, 200), BorderLayout.CENTER);
    body2.add(regPane, "regions");
    body2.add(textPane, "text");
    JPanel head = new JPanel();
    head.setLayout(new javax.swing.BoxLayout(head, javax.swing.BoxLayout.Y_AXIS));
    title.setAlignmentX(0f);
    meaning.setAlignmentX(0f);
    head.add(title);
    head.add(javax.swing.Box.createVerticalStrut(2));
    head.add(meaning);
    head.add(javax.swing.Box.createVerticalStrut(12));
    JPanel right = new JPanel(new BorderLayout());
    right.add(head, BorderLayout.NORTH);
    right.add(body2, BorderLayout.CENTER);
    right.setPreferredSize(new java.awt.Dimension(300, 10));

    JPanel center = new JPanel(new BorderLayout(16, 0));
    center.add(plainScroll(table, 620, 400), BorderLayout.CENTER);
    center.add(right, BorderLayout.EAST);
    JPanel body = new JPanel(new BorderLayout(0, 8));
    body.add(center, BorderLayout.CENTER);
    body.add(Ui.muted("<html>Each report gets a monitor; each group gets one plot. Reports, monitors and plots are stored in folders Predefined / &lt;group&gt;. "
        + "Reports with a location write the x, y, z of the extreme cell to the Output window.<br>List: config/standard_reports.csv.</html>"), BorderLayout.SOUTH);
    for (int i = 0; i < rows.size(); i++) {   // select the first report that can be created
      if (rows.get(i) instanceof StdReport && ((StdReport) rows.get(i)).why == null) { table.setRowSelectionInterval(i, i); break; }
    }
    if (table.getSelectedRow() < 0) for (int i = 0; i < rows.size(); i++) {
      if (rows.get(i) instanceof StdReport) { table.setRowSelectionInterval(i, i); break; }
    }
    if (cur[0] == null) fill[0].run();
    return body;
  }

  // =====================================================================================================
  // Reports per object
  // =====================================================================================================

  /** Defaults for config/report_names.csv. kind is pattern, quantity or statistic.
   *  The pattern holds {q} for the quantity code, {s} for the statistic code and {o} for the object name.
   *  A quantity key is a field function name, or "<name>:magnitude" for the magnitude of a vector. */
  static final String[] OBJ_COLS = {"kind", "key", "code"};

  static final String[][] OBJ_NAMES = {
      {"pattern", "", "r_{q}_{s}_{o}"},
      {"quantity", "Temperature", "T"}, {"quantity", "Pressure", "p"}, {"quantity", "Velocity:magnitude", "U"}, {"quantity", "BoundaryHeatFlux", "q"},
      {"statistic", "maximum", "max"}, {"statistic", "minimum", "min"}, {"statistic", "area average", "aavg"},
      {"statistic", "mass-flow average", "mfavg"}, {"statistic", "surface integral", "int"}, {"statistic", "volume average", "vavg"}};

  static final String[] OBJ_STATS = {"maximum", "minimum", "area average", "mass-flow average", "surface integral", "volume average"};

  /** Report class of a statistic. */
  static String statClass(String stat) {
    switch (stat) {
      case "maximum": return "star.base.report.MaxReport";
      case "minimum": return "star.base.report.MinReport";
      case "area average": return "star.base.report.AreaAverageReport";
      case "mass-flow average": return "star.flow.MassFlowAverageReport";
      case "surface integral": return "star.base.report.SurfaceIntegralReport";
      case "volume average": return "star.base.report.VolumeAverageReport";
      default: return stat;
    }
  }

  /** Maximum and minimum fit boundaries and regions, volume average fits regions, the others fit boundaries. */
  static boolean statFits(String stat, boolean region) {
    if (stat.equals("maximum") || stat.equals("minimum")) return true;
    return stat.equals("volume average") == region;
  }

  /** The name rule: pattern and the codes of quantities (by key) and statistics. */
  static final class ObjNames {
    String pattern = "r_{q}_{s}_{o}";
    final Map<String, String> q = new LinkedHashMap<>(), s = new LinkedHashMap<>();

    String stat(String stat) { String c = s.get(stat); return c == null || c.isEmpty() ? objToken(stat) : c; }

    String name(String qCode, String sCode, String obj) {
      return pattern.replace("{q}", qCode).replace("{s}", sCode).replace("{o}", obj);
    }
  }

  ObjNames objNames() {
    ObjNames n = new ObjNames();
    for (String[] d : OBJ_NAMES) if (d[0].equals("statistic")) n.s.put(d[1], d[2]);
    boolean anyQ = false;
    for (String[] r : config("report_names.csv", OBJ_COLS, OBJ_NAMES)) {
      if (r[0] == null) continue;
      String k = r[0].trim().toLowerCase(Locale.ROOT), key = r[1] == null ? "" : r[1].trim(), code = r[2] == null ? "" : r[2].trim();
      if (k.equals("pattern") && code.contains("{o}")) n.pattern = code;
      else if (k.equals("statistic") && !key.isEmpty() && !code.isEmpty()) n.s.put(key.toLowerCase(Locale.ROOT), code);
      else if (k.equals("quantity") && !key.isEmpty()) { n.q.put(key, code.isEmpty() ? objToken(key) : code); anyQ = true; }
    }
    if (!anyQ) for (String[] d : OBJ_NAMES) if (d[0].equals("quantity")) n.q.put(d[1], d[2]);
    return n;
  }

  /** An object name as part of a report name. Blanks, dots, slashes and colons become '-'. */
  static String objToken(String s) {
    return s.trim().replaceAll("[\\s./\\\\:]+", "-").replaceAll("^-+|-+$", "");
  }

  /** A quantity on the By object page. ff is null offline. */
  static final class ObjQty {
    String key, code, label, ffName;
    Object ff;
    boolean pick;
  }

  /** A boundary or region that reports can be computed on. name is its part of the report name. */
  static final class ObjTarget {
    Object o;
    String name, region = "", kind = "";   // kind: prefix (WALL ...), "region", "interface", "derived" or ""
    String sub = "";                       // derived parts: the type, e.g. "Plane section"
    Cont cont;                             // continuum of the region, or null
    boolean region() { return kind.equals("region"); }
    boolean pick;
  }

  /** A line of the plan: a report to create, one that exists, or an existing report to rename. */
  static final class ObjRow {
    String name, action, note = "", cls, plotKey, plotTitle;   // action: create | exists | rename | n/a
    Object ff, report;
    List<Object> parts = new ArrayList<>();
    boolean pick;
  }

  /** The reports of the simulation: names, definition signatures (class|field|objects) and proposed renames. */
  static final class ObjState {
    final Set<String> names = new HashSet<>();
    final Map<String, String> sigs = new HashMap<>();
    final List<ObjRow> renames = new ArrayList<>();
  }

  static String objSig(String cls, String ffName, List<String> parts) {
    List<String> p = new ArrayList<>(parts);
    Collections.sort(p);
    return cls + "|" + ffName + "|" + String.join(",", p);
  }

  static String ffName(Object ff) {
    try { return ff == null ? "" : ((FieldFunction) ff).getFunctionName(); } catch (Throwable t) { return nm(ff); }
  }

  /** Field function of a quantity key ("Temperature", "Velocity:magnitude"), or null. */
  Object objField(String key) {
    int c = key.indexOf(':');
    Object f = fieldFunction(c < 0 ? key : key.substring(0, c));
    if (f == null || c < 0) return f;
    if (key.substring(c + 1).trim().equalsIgnoreCase("magnitude")) {
      try { return ((FieldFunction) f).getMagnitudeFunction(); } catch (Throwable t) { return null; }
    }
    return null;
  }

  /** The quantities of the name rule that this simulation has. */
  List<ObjQty> objQuantities(ObjNames n) {
    List<ObjQty> out = new ArrayList<>();
    for (Map.Entry<String, String> e : n.q.entrySet()) {
      Object f = objField(e.getKey());
      if (f == null) continue;
      ObjQty q = new ObjQty();
      q.key = e.getKey();
      q.code = e.getValue();
      q.ff = f;
      q.ffName = ffName(f);
      q.label = nm(f);
      out.add(q);
    }
    return out;
  }

  /** The other scalar field functions, for More fields. The code is made from the function name. */
  List<ObjQty> objOtherFields(List<ObjQty> have) {
    Set<String> skip = new HashSet<>();
    for (ObjQty q : have) skip.add(q.ffName);
    List<ObjQty> out = new ArrayList<>();
    try {
      for (FieldFunction f : sim.getFieldFunctionManager().getObjects()) {
        String fn = f.getFunctionName();
        if (skip.contains(fn) || f.getTypeAsEnum() != FieldFunctionTypeOption.Type.SCALAR) continue;
        ObjQty q = new ObjQty();
        q.key = fn;
        q.code = objToken(fn);
        q.ff = f;
        q.ffName = fn;
        q.label = nm(f);
        out.add(q);
      }
    } catch (Throwable t) { log.na("field functions", t); }
    out.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
    return out;
  }

  /** Boundaries and regions. Interface boundaries made by STAR-CCM+ are skipped. A boundary name found in
   *  several regions gets the suffix _<region>. */
  List<ObjTarget> objTargets() {
    List<ObjTarget> out = new ArrayList<>();
    Map<String, Integer> seen = new HashMap<>();
    List<Cont> conts = continua();
    for (Region r : sim.getRegionManager().getRegions()) {
      for (Boundary b : r.getBoundaryManager().getBoundaries()) {
        if (isInterfaceBoundary(b)) continue;
        ObjTarget x = new ObjTarget();
        x.o = b;
        x.cont = contOf(conts, r);
        String n = nm(b);
        x.name = objToken(n.substring(n.lastIndexOf('.') + 1));
        x.region = nm(r);
        String t = bcToken(n);
        x.kind = t == null ? "" : t;
        seen.merge(x.name, 1, Integer::sum);
        out.add(x);
      }
    }
    for (ObjTarget x : out) if (seen.get(x.name) > 1) x.name = x.name + "_" + objToken(x.region);
    for (Region r : sim.getRegionManager().getRegions()) {
      ObjTarget x = new ObjTarget();
      x.o = r;
      x.name = objToken(nm(r));
      x.region = nm(r);
      x.kind = "region";
      x.cont = contOf(conts, r);
      out.add(x);
    }
    for (Region r : sim.getRegionManager().getRegions()) {   // interface boundaries made by STAR-CCM+
      for (Boundary b : r.getBoundaryManager().getBoundaries()) {
        if (!isInterfaceBoundary(b)) continue;
        ObjTarget x = new ObjTarget();
        x.o = b;
        x.name = objToken(nm(b).replaceAll("[\\[\\]()]", " ").trim()) + "_" + objToken(nm(r));
        x.region = nm(r);
        x.kind = "interface";
        x.cont = contOf(conts, r);
        out.add(x);
      }
    }
    try {
      for (Object p : sim.getPartManager().getObjects()) {   // derived parts: planes, probes, iso-surfaces ...
        ObjTarget x = new ObjTarget();
        x.o = p;
        x.name = objToken(nm(p));
        x.kind = "derived";
        x.sub = derivedType(p);
        out.add(x);
      }
    } catch (Throwable t) { log.na("derived parts", t); }
    return out;
  }

  /** The reports of the simulation and the renames to the rule. A rename is proposed for a report of one of the
   *  six statistics on one object whose name differs from the rule. Standard reports and duplicate names are left. */
  ObjState objState(ObjNames n, List<ObjQty> qs, List<ObjTarget> objs) {
    ObjState st = new ObjState();
    Map<Object, String> tn = new HashMap<>();
    for (ObjTarget x : objs) tn.put(x.o, x.name);
    Map<String, String> codes = new HashMap<>();
    for (ObjQty q : qs) codes.put(q.ffName, q.code);
    Set<String> std = new HashSet<>();
    for (String[] d : STANDARD_REPORTS) std.add(d[0]);
    try { for (String[] d : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) if (d[0] != null) std.add(d[0].trim()); }
    catch (Throwable t) { /* built-in list only */ }
    List<Object> reports = new ArrayList<>(sim.getReportManager().getObjects());
    for (Object r : reports) st.names.add(nm(r));
    Set<String> taken = new HashSet<>(st.names);
    for (Object r : reports) {
      String cls = r.getClass().getName(), stat = null;
      for (String s : OBJ_STATS) if (statClass(s).equals(cls)) stat = s;
      if (stat == null) continue;
      Object ff = Reflect.tryCall(r, "getFieldFunction");
      if (ff == null) continue;
      String fn = ffName(ff);
      List<Object> parts = partsOf(r);
      List<String> pn = new ArrayList<>();
      for (Object p : parts) pn.add(tn.containsKey(p) ? tn.get(p) : nm(p));
      st.sigs.put(objSig(cls, fn, pn), nm(r));
      if (parts.size() != 1 || !tn.containsKey(parts.get(0))) continue;
      String old = nm(r);
      String code = codes.containsKey(fn) ? codes.get(fn) : objToken(fn);
      String nn = n.name(code, n.stat(stat), pn.get(0));
      if (old.equals(nn) || std.contains(old) || taken.contains(nn)) continue;
      taken.add(nn);
      ObjRow x = new ObjRow();
      x.action = "rename";
      x.name = nn;
      x.note = old;
      x.report = r;
      st.renames.add(x);
    }
    return st;
  }

  /** The reports for the ticked quantities, statistics and objects, one per object or one over all of them. */
  static List<ObjRow> objPlan(ObjNames n, List<ObjQty> qs, List<String> stats, List<ObjTarget> objs, boolean combine, String label,
      String plotMode, ObjState st) {
    List<ObjRow> out = new ArrayList<>();
    List<ObjTarget> picked = new ArrayList<>();
    for (ObjTarget x : objs) if (x.pick) picked.add(x);
    if (picked.isEmpty()) return out;
    List<List<ObjTarget>> sets = new ArrayList<>();
    if (combine) sets.add(picked);
    else for (ObjTarget x : picked) sets.add(Collections.singletonList(x));
    Set<String> seen = new HashSet<>();
    for (ObjQty q : qs) {
      if (!q.pick) continue;
      for (String s : stats) {
        for (List<ObjTarget> set : sets) {
          boolean reg = false, bnd = false;
          List<String> pn = new ArrayList<>();
          ObjRow r = new ObjRow();
          String need = fieldNeeds(q.ffName == null ? "" : q.ffName), lack = null;
          for (ObjTarget x : set) {   // objects whose continuum does not have the field are left out
            String no = x.cont == null ? null : x.cont.lacks(need);
            if (no != null) { lack = x.cont.name + ": " + no; continue; }
            reg |= x.region(); bnd |= !x.region(); pn.add(x.name); r.parts.add(x.o);
          }
          String obj = combine ? objToken(label == null || label.trim().isEmpty() ? "group" : label) : set.get(0).name;
          String sc = n.stat(s);
          r.name = n.name(q.code, sc, obj);
          r.cls = statClass(s);
          r.ff = q.ff;
          if (plotMode.equals("quantity")) { r.plotKey = q.code + "_" + sc; r.plotTitle = q.code + "_" + sc; }
          else if (plotMode.equals("object")) { r.plotKey = obj; r.plotTitle = obj; }
          String sig = objSig(r.cls, q.ffName, pn);
          if (r.parts.isEmpty()) { r.action = "n/a"; r.note = lack == null ? "no object" : lack; }
          else if (reg && bnd) { r.action = "n/a"; r.note = "boundaries and regions in one report"; }
          else if (!statFits(s, reg)) { r.action = "n/a"; r.note = s + (reg ? ": boundaries only" : ": regions only"); }
          else if (st.names.contains(r.name) || seen.contains(r.name)) { r.action = "exists"; r.note = "name in use"; }
          else if (st.sigs.containsKey(sig)) { r.action = "exists"; r.note = "same report: " + st.sigs.get(sig); }
          else { r.action = "create"; r.pick = true; }
          seen.add(r.name);
          out.add(r);
        }
      }
    }
    return out;
  }

  /** Replaces ${old} by ${nn} in expression reports and field functions, and renames the monitor "<old> Monitor". */
  int objRenameRefs(String old, String nn) {
    int n = 0;
    String a = "${" + old + "}", b = "${" + nn + "}";
    List<Object> withDef = new ArrayList<>(sim.getReportManager().getObjects());
    try { withDef.addAll(sim.getFieldFunctionManager().getObjects()); } catch (Throwable t) { /* reports only */ }
    for (Object o : withDef) {
      Object d = Reflect.tryCall(o, "getDefinition");
      if (d instanceof String && ((String) d).contains(a)) {
        try {
          Reflect.invoke(o, "setDefinition", ((String) d).replace(a, b));
          log.line("  " + nm(o) + ": " + a + " -> " + b);
          n++;
        } catch (Throwable t) { log.na("expression of " + nm(o), t); }
      }
    }
    for (Object m : sim.getMonitorManager().getObjects()) {
      if (nm(m).equals(old + " Monitor")) ((NamedObject) m).setPresentationName(nn + " Monitor");
    }
    return n;
  }

  /** Creates and renames the ticked rows. Each new report gets a monitor, plots follow the plot key, and the new
   *  objects go to the folders "By object". */
  String objApply(List<ObjRow> rows, String plotMode) {
    int made = 0, ren = 0, bad = 0;
    Map<String, List<Object>> groups = new LinkedHashMap<>();
    Map<String, String> titles = new HashMap<>();
    List<Object> reports = new ArrayList<>();
    for (ObjRow r : rows) {
      if (!r.pick) continue;
      if (r.action.equals("rename")) {
        try {
          String old = nm(r.report);
          ((NamedObject) r.report).setPresentationName(r.name);
          log.line("  renamed " + old + " -> " + r.name);
          objRenameRefs(old, r.name);
          ren++;
        } catch (Throwable t) { log.na("rename of " + r.note, t); bad++; }
      } else if (r.action.equals("create")) {
        try {
          Object rep = Reflect.invoke(sim.getReportManager(), "createReport", Reflect.cls(r.cls));
          ((NamedObject) rep).setPresentationName(r.name);
          Reflect.invoke(rep, "setFieldFunction", r.ff);
          Reflect.invoke(Reflect.invoke(rep, "getParts"), "setObjects", new NeoObjectVector(r.parts.toArray()));
          log.line("  created " + r.name);
          reports.add(rep);
          String k = r.plotKey == null ? "" : r.plotKey;
          groups.computeIfAbsent(k, x -> new ArrayList<>()).add(rep);
          if (r.plotTitle != null) titles.put(k, r.plotTitle);
          made++;
        } catch (Throwable t) { log.na("report " + r.name, t); bad++; }
      }
    }
    List<Object> monitors = new ArrayList<>(), plots = new ArrayList<>();
    for (Map.Entry<String, List<Object>> g : groups.entrySet()) {
      String pt = plotMode.equals("none") ? null : titles.get(g.getKey());
      Object[] mp = monitorsAndPlot(g.getValue(), pt, pt == null ? null : "pl_" + pt);
      monitors.addAll((List<?>) mp[0]);
      if (mp[1] != null) plots.add(mp[1]);
    }
    if (!reports.isEmpty()) {
      toFolder(sim.getReportManager(), "By object", reports);
      toFolder(sim.getMonitorManager(), "By object", monitors);
      if (!plots.isEmpty()) toFolder(sim.getPlotManager(), "By object", plots);
    }
    String s = (made > 0 ? made + (made == 1 ? " report" : " reports") + " with monitors" + (plots.isEmpty() ? "" : " and " + plots.size()
        + (plots.size() == 1 ? " plot" : " plots")) + " created" : "") + (made > 0 && ren > 0 ? ", " : "")
        + (ren > 0 ? ren + (ren == 1 ? " report" : " reports") + " renamed" : "");
    if (s.isEmpty()) s = "Nothing done";
    return s + "." + (bad > 0 ? " " + bad + " failed: see the Output window." : "");
  }

  // ----- Reports window -----

  /** One report on the In this simulation page. rename is its rename to the rule, or null. */
  static final class InvRow {
    Object report;
    String name = "", type = "", field = "", on = "", onTip = "", folder = "";
    ObjRow rename;
  }

  /** The data shown in the Reports window, read again after each action. */
  static final class ReportsData {
    List<StdReport> std = new ArrayList<>();
    List<Object> every = new ArrayList<>();
    ObjState obj = new ObjState();
    List<InvRow> inv = new ArrayList<>();
    int reports, monitors, plots;
    List<SelTarget> targets = new ArrayList<>();
    List<RepInfo> reps = new ArrayList<>();
    List<PlotInfo> plotList = new ArrayList<>();
    Set<String> plotNames = new HashSet<>();
    List<ObjSet> sets = new ArrayList<>();
  }

  /** Reports of one quantity and statistic on objects of one type: kind is the type prefix, "region" or "" (no prefix).
   *  have counts the objects of that type with such a report on them alone, total the objects of that type. */
  static final class ObjSet {
    String ffName, stat, kind, label;
    int have, total;
  }

  /** Action of the Reports window. what is "std" with StdReport rows, or "obj" with ObjRow rows to create or rename. */
  interface ReportsAct {
    String run(String what, List<?> rows, String plotMode);
  }

  ReportsData reportsData(ObjNames n, List<ObjQty> qs, List<ObjTarget> objs) {
    ReportsData d = new ReportsData();
    d.std = stdPlan();
    for (Region r : sim.getRegionManager().getRegions()) d.every.addAll(r.getBoundaryManager().getBoundaries());
    d.obj = objState(n, qs, objs);
    d.inv = inventory(d.obj);
    try { manageData(d); } catch (Throwable t) { log.na("reports and plots of the simulation", t); }
    d.reports = sim.getReportManager().getObjects().size();
    d.monitors = sim.getMonitorManager().getObjects().size();
    d.plots = sim.getPlotManager().getObjects().size();
    for (Object p : sim.getPlotManager().getObjects()) d.plotNames.add(nm(p));
    try { d.sets = objSets(n, qs, objs); } catch (Throwable t) { log.na("report sets", t); }
    return d;
  }

  /** The sets of per-object reports in the simulation, from the reports of one statistic on one object. Standard
   *  reports are left out. */
  List<ObjSet> objSets(ObjNames n, List<ObjQty> qs, List<ObjTarget> objs) {
    Map<Object, ObjTarget> byObj = new IdentityHashMap<>();
    Map<String, Integer> total = new HashMap<>();
    for (ObjTarget x : objs) {
      byObj.put(x.o, x);
      total.merge(x.region() ? "region" : x.kind, 1, Integer::sum);
    }
    Set<String> std = new HashSet<>();   // standard reports belong to the Standard tab
    for (String[] d : STANDARD_REPORTS) std.add(d[0]);
    try { for (String[] d : config("standard_reports.csv", STD_COLS, STANDARD_REPORTS)) if (d[0] != null) std.add(d[0].trim()); }
    catch (Throwable t) { /* built-in list only */ }
    Map<String, Set<Object>> cover = new LinkedHashMap<>();
    for (Object r : sim.getReportManager().getObjects()) {
      if (std.contains(nm(r))) continue;
      String stat = null;
      for (String st : OBJ_STATS) if (statClass(st).equals(r.getClass().getName())) stat = st;
      if (stat == null) continue;
      Object ff = Reflect.tryCall(r, "getFieldFunction");
      List<Object> parts = partsOf(r);
      if (ff == null || parts.size() != 1 || !byObj.containsKey(parts.get(0))) continue;
      ObjTarget t = byObj.get(parts.get(0));
      cover.computeIfAbsent(ffName(ff) + "|" + stat + "|" + (t.region() ? "region" : t.kind), k -> new HashSet<>()).add(t.o);
    }
    Map<String, String> codes = new HashMap<>();
    for (ObjQty q : qs) codes.put(q.ffName, q.code);
    List<ObjSet> out = new ArrayList<>();
    for (Map.Entry<String, Set<Object>> e : cover.entrySet()) {
      String[] k = e.getKey().split("\\|", -1);
      ObjSet x = new ObjSet();
      x.ffName = k[0];
      x.stat = k[1];
      x.kind = k[2];
      x.have = e.getValue().size();
      x.total = total.getOrDefault(x.kind, x.have);
      x.label = (codes.containsKey(x.ffName) ? codes.get(x.ffName) : objToken(x.ffName)) + " " + n.stat(x.stat) + " on "
          + (x.kind.equals("region") ? "regions" : x.kind.isEmpty() ? "other surfaces" : x.kind.equals("derived") ? "derived parts"
          : x.kind.equals("interface") ? "interfaces" : x.kind);
      out.add(x);
    }
    out.sort(java.util.Comparator.comparing((ObjSet x) -> x.kind).thenComparing(x -> x.label));
    return out;
  }

  /** Plain name of a report type. */
  static String reportType(Object r) {
    String c = r.getClass().getSimpleName();
    for (String s : OBJ_STATS) if (statClass(s).endsWith("." + c)) return s;
    switch (c) {
      case "MassFlowReport": return "mass flow";
      case "HeatTransferReport": return "heat flow";
      case "ExpressionReport": return "expression";
      case "StatisticsReport": return "statistics";
      default: return c.replaceAll("Report$", "").replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
    }
  }

  /** All reports of the simulation with type, field or definition, objects, folder and rename to the rule. */
  List<InvRow> inventory(ObjState st) {
    Map<Object, ObjRow> ren = new IdentityHashMap<>();
    for (ObjRow r : st.renames) ren.put(r.report, r);
    star.base.neo.ClientServerObjectGroupManager gm = null;
    try { gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(sim.getReportManager(), "getGroupsManager"); } catch (Throwable t) { /* no folders */ }
    List<InvRow> out = new ArrayList<>();
    for (Object r : sim.getReportManager().getObjects()) {
      InvRow x = new InvRow();
      x.report = r;
      x.name = nm(r);
      x.type = reportType(r);
      Object def = Reflect.tryCall(r, "getDefinition");
      if (def instanceof String) x.field = (String) def;
      else {
        Object ff = Reflect.tryCall(r, "getFieldFunction");
        if (ff != null) x.field = nm(ff);
        else {
          Object m = Reflect.tryCall(r, "getMonitor");
          if (m != null) x.field = "monitor " + nm(m);
        }
      }
      List<Object> parts = def instanceof String ? new ArrayList<>() : partsOf(r);
      List<String> pn = new ArrayList<>();
      for (Object p : parts) { String s = nm(p); pn.add(s.substring(s.lastIndexOf('.') + 1)); }
      x.on = pn.isEmpty() ? "" : pn.size() == 1 ? pn.get(0) : pn.size() + " objects";
      x.onTip = String.join(", ", pn);
      if (gm != null && r instanceof star.base.neo.ClientServerObject) {
        try {
          x.folder = folderPath(gm, r);
        } catch (Throwable t) { /* no folder */ }
      }
      x.rename = ren.get(r);
      out.add(x);
    }
    out.sort(java.util.Comparator.comparing(a -> treeKey(a.folder, a.name)));
    return out;
  }

  // ----- Reports window: In this simulation (edit the objects of reports and the curves of plots) -----

  /** An object a report can be computed on, as listed in the object selector. group: the heading it is listed under. */
  static final class SelTarget {
    Object o;
    String name = "", region = "", group = "", kind = "";   // kind: boundary, interface, region, derived
    Cont cont;                                              // continuum of the region, or null
  }

  /** Folder of an object in the tree of its manager, nested folders joined by "/"; "" at the top. */
  static String folderPath(star.base.neo.ClientServerObjectGroupManager gm, Object o) {
    try {
      String p = findIn(gm.getObjects(), "", o, 0);
      return p == null ? "" : p;
    } catch (Throwable t) {
      return "";
    }
  }

  /** Path of the deepest folder holding o, searched from the top folders down. */
  static String findIn(Collection<?> groups, String prefix, Object o, int depth) {
    if (depth > 20) return null;
    for (Object g : groups) {
      if (!(g instanceof star.base.neo.ClientServerObjectGroup)) continue;
      star.base.neo.ClientServerObjectGroup f = (star.base.neo.ClientServerObjectGroup) g;
      String p = prefix + nm(f).replace("/", "\u2215");
      String sub = findIn(f.getGroupsManager().getObjects(), p + "/", o, depth + 1);
      if (sub != null) return sub;
      if (f.getObjects().contains(o)) return p;
    }
    return null;
  }

  /** Sort key of a tree row: in each folder, sub-folders first, then the objects by name. */
  static String treeKey(String folder, String name) {
    StringBuilder b = new StringBuilder();
    if (!folder.isEmpty()) for (String f : folder.split("/")) b.append('0').append(f.toLowerCase(Locale.ROOT)).append('\u0001');
    return b.append('1').append(name.toLowerCase(Locale.ROOT)).toString();
  }

  /** A report of the simulation for the In this simulation page. */
  static final class RepInfo {
    Object report, monitor;
    String name = "", type = "", field = "", folder = "";
    List<Object> parts = new ArrayList<>();
    final List<String> plots = new ArrayList<>();
    final List<String> usedBy = new ArrayList<>();   // reports and field functions that use it (formula or mean)
    String need = "";                                 // what its field needs in a region (fieldNeeds)
    boolean query, formula, hasParts;
    int criteria;                                     // stopping criteria on its monitor
    String head;                                      // a folder heading row of the table: the folder path

    /** A report with an objects list that is empty: shown in amber. */
    boolean empty() { return hasParts && !query && parts.isEmpty(); }
  }

  /** A monitor plot with its curves (monitors), in order. */
  static final class PlotInfo {
    Object plot;
    String name = "", folder = "";
    String head;                                      // a folder heading row of the table: the folder path
    final List<Object> monitors = new ArrayList<>();
    final List<String> curves = new ArrayList<>();
  }

  /** Type of a derived part for its sub-group, e.g. PlaneSection -> "Plane section". */
  static String derivedType(Object p) {
    return Ui.cap(cls(p).replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT));
  }

  /** Objects for the selector: boundaries by type prefix, interface boundaries, regions, derived parts by type. */
  List<SelTarget> selTargets() {
    List<SelTarget> out = new ArrayList<>();
    List<Cont> conts = continua();
    for (Region r : sim.getRegionManager().getRegions()) {
      for (Boundary b : r.getBoundaryManager().getBoundaries()) {
        SelTarget x = new SelTarget();
        x.o = b;
        x.name = nm(b);
        x.region = nm(r);
        x.cont = contOf(conts, r);
        if (isInterfaceBoundary(b)) { x.kind = "interface"; x.group = "Interfaces"; }
        else { String t = bcToken(nm(b)); x.kind = "boundary"; x.group = t == null ? "Other surfaces" : t; }
        out.add(x);
      }
    }
    for (Region r : sim.getRegionManager().getRegions()) {
      SelTarget x = new SelTarget();
      x.o = r;
      x.name = nm(r);
      x.region = nm(r);
      x.kind = "region";
      x.cont = contOf(conts, r);
      x.group = conts.size() > 1 && x.cont != null ? "Regions/" + x.cont.name : "Regions";   // a sub-group per continuum
      out.add(x);
    }
    try {
      for (Object p : sim.getPartManager().getObjects()) {
        SelTarget x = new SelTarget();
        x.o = p;
        x.name = nm(p);
        x.kind = "derived";
        x.group = "Derived parts/" + derivedType(p);   // "/": a sub-group of Derived parts
        out.add(x);
      }
    } catch (Throwable t) { log.na("derived parts", t); }
    return out;
  }

  /** Reports, plots and selectable objects of the simulation for the In this simulation page. */
  void manageData(ReportsData d) {
    d.targets = selTargets();
    Map<Object, Object> mon = new IdentityHashMap<>();
    for (Object m : sim.getMonitorManager().getObjects()) {
      if (!(m instanceof ReportMonitor)) continue;
      Object rep = Reflect.tryCall(m, "getReport");
      if (rep != null && !mon.containsKey(rep)) mon.put(rep, m);
    }
    Map<Object, List<String>> plotsOf = new IdentityHashMap<>();
    star.base.neo.ClientServerObjectGroupManager pgm = null;
    try { pgm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(sim.getPlotManager(), "getGroupsManager"); } catch (Throwable t) { /* no folders */ }
    for (Object p : sim.getPlotManager().getObjects()) {
      if (!(p instanceof MonitorPlot) || "ResidualPlot".equals(cls(p))) continue;
      PlotInfo pi = new PlotInfo();
      pi.plot = p;
      pi.name = nm(p);
      if (pgm != null) pi.folder = folderPath(pgm, p);
      for (Object m : ((MonitorPlot) p).getObjects()) {
        pi.monitors.add(m);
        pi.curves.add(nm(m));
        Object rep = Reflect.tryCall(m, "getReport");
        if (rep != null) plotsOf.computeIfAbsent(rep, k -> new ArrayList<>()).add(pi.name);
      }
      d.plotList.add(pi);
    }
    d.plotList.sort(java.util.Comparator.comparing(a -> treeKey(a.folder, a.name)));
    Map<Object, Integer> crit = new IdentityHashMap<>();
    try {
      for (Object c : sim.getSolverStoppingCriterionManager().getObjects()) {
        Object m = Reflect.tryCall(c, "getMonitor");
        if (m != null) crit.merge(m, 1, Integer::sum);
      }
    } catch (Throwable t) { log.na("stopping criteria", t); }
    List<Object[]> users = new ArrayList<>();   // {object, definition or null, monitor or null}
    for (Object r : sim.getReportManager().getObjects()) {
      Object def = Reflect.tryCall(r, "getDefinition");
      users.add(new Object[] {r, def instanceof String ? def : null, Reflect.tryCall(r, "getMonitor")});
    }
    try {
      for (Object f : sim.getFieldFunctionManager().getObjects()) {
        if (!(f instanceof UserFieldFunction)) continue;
        Object def = Reflect.tryCall(f, "getDefinition");
        if (def instanceof String) users.add(new Object[] {f, def, null});
      }
    } catch (Throwable t) { log.na("field functions", t); }
    for (InvRow v : d.inv) {
      RepInfo x = new RepInfo();
      x.report = v.report;
      x.name = v.name;
      x.type = v.type;
      x.field = v.field;
      x.folder = v.folder;
      Object rff = Reflect.tryCall(v.report, "getFieldFunction");
      x.need = rff == null ? "" : fieldNeeds(ffName(rff));
      x.formula = Reflect.tryCall(v.report, "getDefinition") instanceof String;
      x.parts = x.formula ? new ArrayList<>() : partsOf(v.report);
      try { x.query = !x.formula && Boolean.TRUE.equals(Reflect.invoke(Reflect.invoke(v.report, "getParts"), "hasQuery")); }
      catch (Throwable t) { x.query = false; }
      x.monitor = mon.get(v.report);
      x.hasParts = !x.formula && Reflect.tryCall(v.report, "getParts") != null;
      x.criteria = x.monitor == null ? 0 : crit.getOrDefault(x.monitor, 0);
      for (Object[] u : users) {
        if (u[0] == v.report) continue;
        if (u[1] != null && ((String) u[1]).contains("${" + v.name + "}") || x.monitor != null && u[2] == x.monitor) x.usedBy.add(nm(u[0]));
      }
      x.plots.addAll(plotsOf.getOrDefault(v.report, Collections.emptyList()));
      d.reps.add(x);
    }
  }

  /** Last change made on the In this simulation page, undone by Undo last change; null when there is none. */
  Runnable lastUndo;
  String lastUndoText = "";

  /** Sets the objects of reports: for each report, its current objects without 'remove', then 'add' in selector order.
   *  Reports selected by a STAR-CCM+ query and formula reports are left. The previous lists are kept for Undo. */
  String applyObjects(List<Object> reports, Set<Object> add, Set<Object> remove, List<Object> order) {
    final Map<Object, List<Object>> before = new IdentityHashMap<>();
    int n = 0, bad = 0, empty = 0;
    for (Object r : reports) {
      try {
        if (Boolean.TRUE.equals(Reflect.invoke(Reflect.invoke(r, "getParts"), "hasQuery"))) continue;
        List<Object> old = partsOf(r), now = new ArrayList<>();
        for (Object o : old) if (!remove.contains(o)) now.add(o);
        for (Object o : order) if (add.contains(o) && !now.contains(o)) now.add(o);
        if (now.equals(old)) continue;
        Reflect.invoke(Reflect.invoke(r, "getParts"), "setObjects", new NeoObjectVector(now.toArray()));
        before.put(r, old);
        log.line("  objects of " + nm(r) + ": " + namesList(old) + " -> " + namesList(now));
        if (now.isEmpty()) empty++;
        n++;
      } catch (Throwable t) {
        log.na("objects of " + nm(r), t);
        bad++;
      }
    }
    if (!before.isEmpty()) {
      lastUndoText = "objects of " + plural(before.size(), "report", "reports");
      lastUndo = () -> {
        for (Map.Entry<Object, List<Object>> e : before.entrySet()) {
          try { Reflect.invoke(Reflect.invoke(e.getKey(), "getParts"), "setObjects", new NeoObjectVector(e.getValue().toArray())); }
          catch (Throwable t) { log.na("undo objects of " + nm(e.getKey()), t); }
        }
      };
    }
    return "Objects changed on " + plural(n, "report", "reports") + "." + (empty > 0 ? " " + plural(empty, "report has", "reports have") + " no objects." : "")
        + (bad > 0 ? " " + bad + " failed: see the Output window." : "");
  }

  /** Sets the curves of a monitor plot. The previous list is kept for Undo. */
  String applyCurves(Object plot, List<Object> monitors) {
    try {
      final MonitorPlot p = (MonitorPlot) plot;
      final List<Object> old = new ArrayList<>(p.getObjects());
      List<Monitor> now = new ArrayList<>();
      for (Object m : monitors) now.add((Monitor) m);
      setCurves(p, now);   // STAR-CCM+ keeps its own order of the curves
      log.line("  curves of " + nm(p) + ": " + namesList(old) + " -> " + namesList(monitors));
      lastUndoText = "curves of " + nm(p);
      lastUndo = () -> {
        List<Monitor> back = new ArrayList<>();
        for (Object m : old) back.add((Monitor) m);
        setCurves(p, back);
      };
      return "Curves of " + nm(p) + " set: " + plural(monitors.size(), "curve", "curves") + ".";
    } catch (Throwable t) {
      log.na("curves of " + nm(plot), t);
      return "Failed: see the Output window.";
    }
  }

  /** Deletes reports with their monitors and the stopping criteria on those monitors; the monitors are taken out of
   *  the plots first. Cannot be undone. */
  String deleteReports(List<Object> reports) {
    int nr = 0, nm = 0, nc = 0, bad = 0;
    Set<Object> emptied = Collections.newSetFromMap(new IdentityHashMap<>());   // plots that lose all their curves
    List<Object> kept = new ArrayList<>();                                         // reports kept with their monitors
    List<String> keptWhy = new ArrayList<>();
    List<Object[]> folders = new ArrayList<>(foldersOf(sim.getReportManager(), reports));
    List<Object> monsAll = new ArrayList<>(), plotsAll = new ArrayList<>();
    for (Object m : sim.getMonitorManager().getObjects()) if (m instanceof ReportMonitor && reports.contains(Reflect.tryCall(m, "getReport"))) monsAll.add(m);
    for (Object p : sim.getPlotManager().getObjects()) if (p instanceof MonitorPlot) for (Object m : monsAll) if (((MonitorPlot) p).getObjects().contains(m)) { plotsAll.add(p); break; }
    folders.addAll(foldersOf(sim.getMonitorManager(), monsAll));
    folders.addAll(foldersOf(sim.getPlotManager(), plotsAll));
    for (Object r : deleteOrder(reports)) {
      try {
        String uses = null;   // a kept report uses this one: it stays too
        for (Object k : kept) if (usesReport(k, r)) uses = nm(k);
        if (uses != null) { kept.add(r); keptWhy.add(nm(r) + " (used by " + uses + ")"); continue; }
        List<Monitor> mons = new ArrayList<>();
        for (Object m : sim.getMonitorManager().getObjects()) if (m instanceof ReportMonitor && Reflect.tryCall(m, "getReport") == r) mons.add((Monitor) m);
        // stopping criteria first; a criterion that stays (STAR-CCM+ 2310 keeps it) keeps its monitor and report:
        // a criterion without its monitor crashes the server when the criteria are read
        String stays = null;
        for (Monitor m : mons) {
          for (Object c : new ArrayList<>(sim.getSolverStoppingCriterionManager().getObjects())) {
            if (Reflect.tryCall(c, "getMonitor") != m) continue;
            if (deleteCriterion(c)) nc++;
            else stays = nm(c);
          }
        }
        if (stays != null) {
          kept.add(r);
          keptWhy.add(nm(r) + " (its stopping criterion " + stays + " could not be deleted: delete it in STAR-CCM+ first)");
          log.line("  kept report " + nm(r) + ": stopping criterion " + stays + " is still in the simulation");
          continue;
        }
        for (Monitor m : mons) {
          for (Object p : sim.getPlotManager().getObjects()) {
            if (!(p instanceof MonitorPlot) || !((MonitorPlot) p).getObjects().contains(m)) continue;
            List<Monitor> keep = new ArrayList<>(((MonitorPlot) p).getObjects());
            keep.remove(m);
            setCurves((MonitorPlot) p, keep);
            if (keep.isEmpty()) emptied.add(p);
          }
          sim.getMonitorManager().removeObjects(m);
          nm++;
        }
        String name = nm(r);
        sim.getReportManager().removeObjects((Report) r);
        log.line("  deleted report " + name + (mons.isEmpty() ? "" : " with " + plural(mons.size(), "monitor", "monitors")));
        nr++;
      } catch (Throwable t) {
        log.na("delete " + nm(r), t);
        bad++;
      }
    }
    lastUndo = null;   // an earlier change may refer to what was deleted
    // a plot left without curves is deleted: STAR-CCM+ 2402 crashes when such a plot gets new monitors
    String pl = "";
    List<Object> gone = new ArrayList<>();
    for (Object p : emptied) if (((MonitorPlot) p).getObjects().isEmpty()) gone.add(p);
    if (!gone.isEmpty()) pl = " " + deletePlots(gone);
    pruneAll(folders);   // folders left empty, and their parents
    return plural(nr, "report", "reports") + " deleted" + (nm > 0 ? ", " + plural(nm, "monitor", "monitors") : "")
        + (nc > 0 ? ", " + plural(nc, "stopping criterion", "stopping criteria") : "") + "." + pl
        + (keptWhy.isEmpty() ? "" : " Kept: " + String.join("; ", keptWhy) + ".") + (bad > 0 ? " " + bad + " failed: see the Output window." : "");
  }

  /** Deletes a stopping criterion and checks that it is gone; tries removeObjects when deleteSolverStoppingCriterion
   *  leaves it in the simulation. Returns true when it is gone. */
  boolean deleteCriterion(Object c) {
    String name = nm(c);
    try { sim.getSolverStoppingCriterionManager().deleteSolverStoppingCriterion((SolverStoppingCriterion) c); }
    catch (Throwable t) { log.na("delete stopping criterion " + name, t); }
    if (!criterionThere(c, name)) return true;
    try { Reflect.invoke(sim.getSolverStoppingCriterionManager(), "removeObjects", (Object) new star.base.neo.ClientServerObject[] {(star.base.neo.ClientServerObject) c}); }
    catch (Throwable t) { log.na("remove stopping criterion " + name, t); }
    return !criterionThere(c, name);
  }

  boolean criterionThere(Object c, String name) {
    for (Object o : sim.getSolverStoppingCriterionManager().getObjects()) if (o == c || name.equals(nm(o))) return true;
    return false;
  }

  /** True when report a uses report b: a formula with ${b}, or a mean (statistics) report of the monitor of b. */
  static boolean usesReport(Object a, Object b) {
    Object def = Reflect.tryCall(a, "getDefinition");
    Object mon = Reflect.tryCall(a, "getMonitor");
    return (def instanceof String && ((String) def).contains("${" + nm(b) + "}")) || (mon != null && Reflect.tryCall(mon, "getReport") == b);
  }

  /** The reports in an order STAR-CCM+ accepts for deletion: a report that uses another one of the list (formula with
   *  ${name}, or mean of its monitor) comes before it. */
  List<Object> deleteOrder(List<Object> reports) {
    Map<Object, Set<Object>> uses = new IdentityHashMap<>();
    for (Object r : reports) {
      Set<Object> u = Collections.newSetFromMap(new IdentityHashMap<>());
      Object def = Reflect.tryCall(r, "getDefinition");
      Object mon = Reflect.tryCall(r, "getMonitor");
      Object of = mon == null ? null : Reflect.tryCall(mon, "getReport");
      for (Object q : reports) {
        if (q == r) continue;
        if ((def instanceof String && ((String) def).contains("${" + nm(q) + "}")) || of == q) u.add(q);
      }
      uses.put(r, u);
    }
    List<Object> left = new ArrayList<>(reports), out = new ArrayList<>();
    while (!left.isEmpty()) {
      Object next = null;
      for (Object r : left) {   // a report no other remaining report uses
        boolean used = false;
        for (Object q : left) used |= q != r && uses.get(q).contains(r);
        if (!used) { next = r; break; }
      }
      if (next == null) next = left.get(0);   // a cycle: keep the given order
      left.remove(next);
      out.add(next);
    }
    return out;
  }

  /** Renames a report (expressions with ${old} and the monitor "<old> Monitor" follow) or a plot. Undo renames back. */
  String renameObject(final Object o, final String nn) {
    final String old = nm(o);
    try {
      final boolean isReport = o instanceof Report;
      ((NamedObject) o).setPresentationName(nn);
      int refs = isReport ? objRenameRefs(old, nn) : 0;
      log.line("  renamed " + (isReport ? "report " : "plot ") + old + " -> " + nn);
      lastUndoText = "rename of " + nn;
      lastUndo = () -> {
        ((NamedObject) o).setPresentationName(old);
        if (isReport) objRenameRefs(nn, old);
      };
      return "Renamed " + old + " to " + nn + (refs > 0 ? ", " + plural(refs, "expression", "expressions") + " updated" : "") + ".";
    } catch (Throwable t) {
      log.na("rename " + old, t);
      return "Failed: see the Output window.";
    }
  }

  /** Deletes monitor plots. Their monitors and reports are kept. Cannot be undone. */
  /** Closes the window of a plot when it is open. STAR-CCM+ 2402 fails when an open plot changes its curves or is
   *  deleted from a macro. Returns true when it was open. */
  static boolean closePlot(Object plot) {
    try {
      if (Boolean.TRUE.equals(Reflect.invoke(plot, "isOpen"))) { Reflect.invoke(plot, "close"); return true; }
    } catch (Throwable t) { /* not a view object */ }
    return false;
  }

  /** Sets the curves of a plot with its window closed. The window is not opened again: in 2402 a plot window that
   *  opens from a macro selects its node in the tree, which fails while the tree is not loaded. */
  static void setCurves(MonitorPlot p, List<? extends Monitor> curves) {
    closePlot(p);
    p.setObjects(new ArrayList<Monitor>(curves));
  }

  /** A new monitor plot with these curves, its window closed. createMonitorPlot(monitors, name) opens a window per
   *  plot in 2402; an empty plot filled afterwards does not need one. */
  MonitorPlot newPlot(List<? extends Monitor> monitors, String name) {
    MonitorPlot p = sim.getPlotManager().createMonitorPlot();
    p.setPresentationName(name);
    closePlot(p);
    p.setObjects(new ArrayList<Monitor>(monitors));
    closePlot(p);
    return p;
  }

  String deletePlots(List<Object> plots) {
    java.util.Vector<StarPlot> ps = new java.util.Vector<>();   // Vector: deletePlots takes a Vector in 2402, a List in 21.04
    List<Object[]> folders = foldersOf(sim.getPlotManager(), plots);
    for (Object p : plots) { closePlot(p); ps.add((StarPlot) p); }
    try {
      List<String> names = new ArrayList<>();
      for (StarPlot p : ps) names.add(nm(p));
      sim.getPlotManager().deletePlots(ps);
      log.line("  deleted plots " + String.join(", ", names));
      pruneAll(folders);
      lastUndo = null;
      return plural(ps.size(), "plot", "plots") + " deleted.";
    } catch (Throwable t) {
      log.na("delete plots", t);
      return "Failed: see the Output window.";
    }
  }

  /** The monitor of a report, created when it has none. */
  Monitor monitorFor(Object report) {
    for (Object m : sim.getMonitorManager().getObjects()) if (m instanceof ReportMonitor && Reflect.tryCall(m, "getReport") == report) return (Monitor) m;
    return ((Report) report).createMonitor();
  }

  /** Puts the monitors of the reports in plots. mode: "one" (one plot named 'name'), "quantity" (one plot per field and
   *  statistic), "object" (one plot per object), "add" (the existing plot 'target'). An existing plot of the same name
   *  gets the curves. */
  String plotSelected(List<Object> reports, String mode, String name, Object target) {
    Map<String, List<Monitor>> groups = new LinkedHashMap<>();
    ObjNames n = objNames();
    for (Object r : reports) {
      Monitor m;
      try { m = monitorFor(r); } catch (Throwable t) { log.na("monitor of " + nm(r), t); continue; }
      String key;
      if (mode.equals("quantity")) {
        Object ff = Reflect.tryCall(r, "getFieldFunction");
        String fn = ff == null ? reportType(r) : ffName(ff), code = n.q.getOrDefault(fn, objToken(fn));
        String st = reportType(r);
        key = code + "_" + (Arrays.asList(OBJ_STATS).contains(st) ? n.stat(st) : objToken(st));
      } else if (mode.equals("object")) {
        List<Object> ps = partsOf(r);
        key = ps.isEmpty() ? "no_objects" : objToken(lastPart(nm(ps.get(0)))) + (ps.size() > 1 ? "_and_" + (ps.size() - 1) : "");
      } else {
        key = mode.equals("add") ? nm(target) : name.trim();
      }
      groups.computeIfAbsent(key, k -> new ArrayList<>()).add(m);
    }
    int made = 0, added = 0;
    final Map<Object, List<Object>> before = new IdentityHashMap<>();
    final List<Object> created = new ArrayList<>();
    for (Map.Entry<String, List<Monitor>> g : groups.entrySet()) {
      try {
        MonitorPlot have = null;
        for (Object p : sim.getPlotManager().getObjects()) if (p instanceof MonitorPlot && nm(p).equals(g.getKey())) have = (MonitorPlot) p;
        if (mode.equals("add")) have = (MonitorPlot) target;
        if (have != null) {
          List<Monitor> all = new ArrayList<>(have.getObjects());
          before.put(have, new ArrayList<Object>(all));
          int k = 0;
          for (Monitor m : g.getValue()) if (!all.contains(m)) { all.add(m); k++; }
          setCurves(have, all);
          added += k;
          log.line("  plot " + nm(have) + ": +" + k + " curve(s)");
        } else {
          MonitorPlot p = newPlot(g.getValue(), g.getKey());
          if (!g.getKey().equals(nm(p))) p.setPresentationName(g.getKey());
          created.add(p);
          made++;
          log.line("  plot " + g.getKey() + " created with " + g.getValue().size() + " curve(s)");
        }
      } catch (Throwable t) { log.na("plot " + g.getKey(), t); }
    }
    if (!before.isEmpty() || !created.isEmpty()) {
      lastUndoText = "plots";
      lastUndo = () -> {   // plots made here are emptied, not deleted
        for (Map.Entry<Object, List<Object>> e : before.entrySet()) {
          List<Monitor> back = new ArrayList<>();
          for (Object m : e.getValue()) back.add((Monitor) m);
          setCurves((MonitorPlot) e.getKey(), back);
        }
        for (Object p : created) setCurves((MonitorPlot) p, new ArrayList<Monitor>());
      };
    }
    return (made > 0 ? plural(made, "plot", "plots") + " created" : "") + (made > 0 && added > 0 ? ", " : "")
        + (added > 0 ? plural(added, "curve", "curves") + " added" : "") + (made + added == 0 ? "Nothing to add" : "") + ".";
  }

  static String namesList(List<?> objs) {
    List<String> n = new ArrayList<>();
    for (Object o : objs) n.add(nm(o));
    return n.isEmpty() ? "(none)" : String.join(", ", n);
  }

  /** Reason an object does not fit a report type, or null: volume average takes regions only, area and mass-flow
   *  average and surface integral take surfaces only. */
  /** notFit, and an object whose continuum does not have the field of one of the reports. */
  static String notFit(String type, Set<String> needs, SelTarget x) {
    String why = notFit(type, x);
    if (why != null || x.cont == null) return why;
    for (String n : needs) {
      String no = x.cont.lacks(n);
      if (no != null) return x.cont.name + ": " + no;
    }
    return null;
  }

  static String notFit(String type, SelTarget x) {
    boolean reg = x.kind.equals("region");
    if (type.equals("volume average") && !reg) return "Volume average: regions only";
    if ((type.equals("area average") || type.equals("mass-flow average") || type.equals("surface integral")) && reg) return Ui.cap(type) + ": surfaces only";
    return null;
  }

  /** The object selector of the Reports window. Ticks are tri-state when several reports are edited together:
   *  0 none of them, 1 some of them, 2 all of them. Swing thread only. */
  static final class ObjSelector {
    final JPanel panel = new JPanel(new BorderLayout(0, 6));
    final List<SelTarget> all = new ArrayList<>();
    final Map<Object, Integer> start = new IdentityHashMap<>(), now = new IdentityHashMap<>();
    final Map<String, List<SelTarget>> groups = new LinkedHashMap<>();
    final List<Object> view = new ArrayList<>();   // String for a heading, else SelTarget
    final Set<String> folded = new HashSet<>();
    java.util.function.Function<SelTarget, String> why = x -> null;
    Runnable changed = () -> { };
    final JTextField filter = Ui.hintField("", "Filter objects  (* and ? allowed)", 18);
    final javax.swing.JCheckBox onlySel = new javax.swing.JCheckBox("Selected only");
    final JLabel count = Ui.muted(" ");
    final javax.swing.table.AbstractTableModel model;
    final JTable table;
    int anchor = -1;
    boolean editable = true;
    static final java.awt.Color HEAD = new java.awt.Color(0xF2, 0xF4, 0xF7);

    ObjSelector() {
      model = new javax.swing.table.AbstractTableModel() {
        private static final long serialVersionUID = 1L;
        @Override public int getRowCount() { return view.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int c) { return new String[] {"", "Object", "Region"}[c]; }
        @Override public Object getValueAt(int r, int c) {
          Object o = view.get(r);
          if (o instanceof String) {
            if (c == 0) return groupState((String) o);
            if (c == 2) return "";
            int k = 0, n = 0;
            for (SelTarget x : members((String) o)) { n++; if (now.getOrDefault(x.o, 0) == 2) k++; }
            String key = (String) o;
            return Ui.groupText(key.substring(key.lastIndexOf('/') + 1), key.contains("/"), k + " of " + n, folded.contains(o));
          }
          SelTarget x = (SelTarget) o;
          return c == 0 ? now.getOrDefault(x.o, 0) : c == 1 ? x.name : x.region;
        }
      };
      table = plainTable(model);
      table.setTableHeader(null);
      table.putClientProperty("simkit.empty", "No object matches the filter.");
      table.getColumnModel().getColumn(0).setMaxWidth(26);
      table.getColumnModel().getColumn(0).setMinWidth(26);
      table.getColumnModel().getColumn(1).setPreferredWidth(240);
      table.getColumnModel().getColumn(2).setPreferredWidth(90);
      final Tick tick = new Tick();
      table.getColumnModel().getColumn(0).setCellRenderer((t, v, sel, f, r, c) -> {
        Object o = view.get(r);
        tick.state = v instanceof Integer ? (Integer) v : 0;
        tick.off = !editable || o instanceof SelTarget && why.apply((SelTarget) o) != null;
        tick.setBackground(t.isRowSelected(r) ? Ui.SEL : o instanceof String ? (((String) o).contains("/") ? Ui.SUB_BG : Ui.GROUP_BG) : java.awt.Color.WHITE);
        tick.setBorder(o instanceof String ? Ui.groupBorder(((String) o).contains("/"), r, 0) : null);
        return tick;
      });
      final javax.swing.table.DefaultTableCellRenderer text = new javax.swing.table.DefaultTableCellRenderer();
      for (int c = 1; c < 3; c++) table.getColumnModel().getColumn(c).setCellRenderer((t, v, sel, f, r, c2) -> {
        text.getTableCellRendererComponent(t, v, false, false, r, c2);
        Object o = view.get(r);
        String w = o instanceof SelTarget ? why.apply((SelTarget) o) : null;
        boolean head = o instanceof String, sub = head && ((String) o).contains("/");
        text.setBackground(t.isRowSelected(r) ? Ui.SEL : head ? (sub ? Ui.SUB_BG : Ui.GROUP_BG) : java.awt.Color.WHITE);
        text.setForeground(w != null ? Ui.FAINT : c2 == 2 ? Ui.MUTED : head ? new java.awt.Color(0x2B, 0x35, 0x42) : java.awt.Color.BLACK);
        int indent = head ? (sub ? 16 : 4) : c2 == 2 ? 4 : ((SelTarget) o).group.contains("/") ? 28 : 16;
        text.setBorder(head ? Ui.groupBorder(sub, r, indent) : BorderFactory.createEmptyBorder(0, indent, 0, 4));
        text.setToolTipText(w);
        return text;
      });
      table.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) {
          int r = table.rowAtPoint(e.getPoint()), c = table.columnAtPoint(e.getPoint());
          if (r < 0) return;
          Object o = view.get(r);
          if (o instanceof String && c != 0) {   // a click on a heading folds or unfolds it
            if (!folded.remove(o)) folded.add((String) o);
            fill();
            return;
          }
          if (c != 0 || !editable) return;
          if (e.isShiftDown() && anchor >= 0 && anchor < view.size()) {   // the range takes the state of the anchor row
            boolean on = stateOf(view.get(anchor)) == 2;
            for (int i = Math.min(anchor, r); i <= Math.max(anchor, r); i++) setRow(view.get(i), on);
          } else {
            setRow(o, stateOf(o) != 2);
            anchor = r;
          }
          after();
        }
      });
      table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("SPACE"), "simkitTick");
      table.getActionMap().put("simkitTick", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) {
          int[] rs = table.getSelectedRows();
          if (rs.length == 0 || !editable) return;
          boolean on = stateOf(view.get(rs[0])) != 2;
          for (int r : rs) setRow(view.get(r), on);
          after();
        }
      });
      filter.putClientProperty("simkit.esc.close", null);
      filter.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
        @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { fill(); }
        @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { fill(); }
        @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { fill(); }
      });
      onlySel.setOpaque(false);
      onlySel.addActionListener(e -> fill());
      JButton selShown = Ui.link("Select shown"), clrShown = Ui.link("Clear shown");
      selShown.setToolTipText("Tick every object listed (after the filter)");
      clrShown.setToolTipText("Untick every object listed (after the filter)");
      selShown.addActionListener(e -> shown(true));
      clrShown.addActionListener(e -> shown(false));
      JPanel tools = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
      tools.add(filter);
      tools.add(onlySel);
      JPanel links = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
      links.add(count);
      links.add(selShown);
      links.add(clrShown);
      JPanel head = new JPanel(new BorderLayout(0, 2));
      head.add(tools, BorderLayout.NORTH);
      head.add(links, BorderLayout.SOUTH);
      panel.add(head, BorderLayout.NORTH);
      panel.add(plainScroll(table, 380, 300), BorderLayout.CENTER);
    }

    /** A tick box with three states, drawn without the look and feel so that "some" shows as a dash. */
    static final class Tick extends javax.swing.JComponent {
      private static final long serialVersionUID = 1L;
      int state;
      boolean off;
      Tick() { setOpaque(true); }
      @Override protected void paintComponent(java.awt.Graphics g0) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setColor(getBackground());
        g.fillRect(0, 0, getWidth(), getHeight());
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        int s = 13, x = (getWidth() - s) / 2, y = (getHeight() - s) / 2;
        java.awt.Color blue = off ? new java.awt.Color(0xB8, 0xC4, 0xD6) : Ui.BLUE;
        if (state > 0) {
          g.setColor(blue);
          g.fillRoundRect(x, y, s, s, 4, 4);
          g.setColor(java.awt.Color.WHITE);
          g.setStroke(new java.awt.BasicStroke(2f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
          if (state == 2) g.drawPolyline(new int[] {x + 3, x + 6, x + 10}, new int[] {y + 7, y + 10, y + 4}, 3);
          else g.drawLine(x + 3, y + s / 2, x + s - 3, y + s / 2);
        } else {
          g.setColor(off ? new java.awt.Color(0xE3, 0xE6, 0xEA) : new java.awt.Color(0x9A, 0xA4, 0xB0));
          g.drawRoundRect(x, y, s - 1, s - 1, 4, 4);
        }
        g.dispose();
        paintBorder(g0);
      }
    }

    /** Loads the objects and the state per object (0, 1, 2) of the reports being edited; groups over 15 objects
     *  start folded. */
    void set(List<SelTarget> targets, Map<Object, Integer> state, boolean canEdit) {
      all.clear();
      all.addAll(targets);
      start.clear();
      now.clear();
      start.putAll(state);
      now.putAll(state);
      editable = canEdit;
      groups.clear();
      List<SelTarget> sorted = new ArrayList<>(targets);
      sorted.sort(java.util.Comparator.comparingInt((SelTarget x) -> x.kind.equals("boundary") ? 0 : x.kind.equals("interface") ? 1
          : x.kind.equals("region") ? 2 : 3).thenComparing(x -> x.group).thenComparing(x -> x.name));
      for (SelTarget x : sorted) groups.computeIfAbsent(x.group, k -> new ArrayList<>()).add(x);
      folded.clear();
      for (Map.Entry<String, List<SelTarget>> g : groups.entrySet()) {
        boolean anyOn = false;
        for (SelTarget x : g.getValue()) anyOn |= now.getOrDefault(x.o, 0) > 0;
        if (g.getValue().size() > 15 && !anyOn) folded.add(g.getKey());
      }
      anchor = -1;
      fill();
    }

    int stateOf(Object o) { return o instanceof String ? groupState((String) o) : now.getOrDefault(((SelTarget) o).o, 0); }

    /** Objects of a heading. A group key "A/B" is the sub-group B of A; the heading A holds all its sub-groups. */
    List<SelTarget> members(String key) {
      if (groups.containsKey(key)) return groups.get(key);
      List<SelTarget> out = new ArrayList<>();
      for (Map.Entry<String, List<SelTarget>> g : groups.entrySet()) if (g.getKey().startsWith(key + "/")) out.addAll(g.getValue());
      return out;
    }

    int groupState(String g) {
      boolean any = false, allOn = true;
      for (SelTarget x : members(g)) {
        if (why.apply(x) != null) continue;
        int s = now.getOrDefault(x.o, 0);
        any |= s > 0;
        allOn &= s == 2;
      }
      return allOn && any ? 2 : any ? 1 : 0;
    }

    void setRow(Object o, boolean on) {
      if (o instanceof String) { for (SelTarget x : members((String) o)) if (why.apply(x) == null) now.put(x.o, on ? 2 : 0); }
      else if (why.apply((SelTarget) o) == null) now.put(((SelTarget) o).o, on ? 2 : 0);
    }

    void shown(boolean on) {
      if (!editable) return;
      for (Object o : view) if (o instanceof SelTarget) setRow(o, on);
      after();
    }

    void after() {
      model.fireTableRowsUpdated(0, Math.max(0, view.size() - 1));
      if (onlySel.isSelected()) fill();
      counts();
      changed.run();
    }

    void counts() {
      int k = 0;
      for (SelTarget x : all) if (now.getOrDefault(x.o, 0) == 2) k++;
      count.setText(k + " of " + all.size() + " selected");
    }

    /** Filter terms separated by blanks all apply; * and ? are wildcards, else a term matches any part of the name. */
    boolean matches(SelTarget x, String[] terms) {
      String s = (x.name + " " + x.region + " " + x.group).toLowerCase(Locale.ROOT);
      for (String t : terms) {
        if (t.isEmpty()) continue;
        if (t.contains("*") || t.contains("?")) {
          String rx = ".*" + Pattern.quote(t).replace("*", "\\E.*\\Q").replace("?", "\\E.\\Q") + ".*";
          if (!s.matches(rx)) return false;
        } else if (!s.contains(t)) return false;
      }
      return true;
    }

    void fill() {
      String[] terms = filter.getText().trim().toLowerCase(Locale.ROOT).split("\\s+");
      boolean q = !filter.getText().trim().isEmpty();
      view.clear();
      boolean open = q || onlySel.isSelected();
      Set<String> parents = new HashSet<>();
      for (Map.Entry<String, List<SelTarget>> g : groups.entrySet()) {
        List<SelTarget> hit = new ArrayList<>();
        for (SelTarget x : g.getValue()) {
          if (onlySel.isSelected() && now.getOrDefault(x.o, 0) == 0) continue;
          if (matches(x, terms)) hit.add(x);
        }
        if (hit.isEmpty()) continue;
        int slash = g.getKey().indexOf('/');
        if (slash > 0) {   // a sub-group: its parent heading first, once; a folded parent hides its sub-groups
          String parent = g.getKey().substring(0, slash);
          if (parents.add(parent)) view.add(parent);
          if (!open && folded.contains(parent)) continue;
        }
        view.add(g.getKey());
        if (open || !folded.contains(g.getKey())) view.addAll(hit);
      }
      model.fireTableDataChanged();
      for (int i = 0; i < view.size(); i++) {   // headings taller than the object rows
        Object o = view.get(i);
        table.setRowHeight(i, o instanceof String ? (((String) o).contains("/") ? Ui.SUB_H : Ui.GROUP_H) : 24);
      }
      counts();
    }

    Set<Object> adds() {
      Set<Object> out = Collections.newSetFromMap(new IdentityHashMap<>());
      for (Map.Entry<Object, Integer> e : now.entrySet()) if (e.getValue() == 2 && start.getOrDefault(e.getKey(), 0) != 2) out.add(e.getKey());
      return out;
    }

    Set<Object> removes() {
      Set<Object> out = Collections.newSetFromMap(new IdentityHashMap<>());
      for (Map.Entry<Object, Integer> e : now.entrySet()) if (e.getValue() == 0 && start.getOrDefault(e.getKey(), 0) != 0) out.add(e.getKey());
      return out;
    }

    List<Object> order() {
      List<Object> out = new ArrayList<>();
      for (List<SelTarget> g : groups.values()) for (SelTarget x : g) out.add(x.o);
      return out;
    }
  }

  /** The In this simulation page: the reports or the plots of the simulation on the left; on the right the objects of
   *  the selected reports, or the curves of the selected plot. Changes are applied with the main button. */
  Page managePage(final ReportsData[] data, final Runnable changed) {
    final Page p = new Page();
    final boolean[] plotsView = {false};
    final List<RepInfo> repRows = new ArrayList<>();   // with folder heading rows (head set) when the tree has folders
    final List<PlotInfo> plotRows = new ArrayList<>();
    final Set<String> foldedR = new HashSet<>(), foldedP = new HashSet<>();
    final JTextField find = Ui.hintField("", "Filter reports", 16);
    final javax.swing.JToggleButton onlyEmpty = Ui.chip("No objects");
    onlyEmpty.setForeground(Ui.AMBER);
    onlyEmpty.setToolTipText("Lists only the reports without objects");
    find.putClientProperty("simkit.esc.close", null);
    final ObjSelector sel = new ObjSelector();
    final JLabel head = new JLabel(" "), note = new JLabel(" ");
    head.setFont(head.getFont().deriveFont(Font.BOLD));
    note.setForeground(Ui.AMBER);
    final JButton undo = Ui.link("Undo last change"), plotSel = new JButton("Plot selected…");
    plotSel.setToolTipText("Puts the monitors of the selected reports in a plot");

    // reports table
    final javax.swing.table.AbstractTableModel rm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return repRows.size(); }
      @Override public int getColumnCount() { return 5; }
      @Override public String getColumnName(int c) { return new String[] {"Report", "Type", "Field", "Objects", "Plots"}[c]; }
      @Override public Object getValueAt(int r, int c) {
        RepInfo x = repRows.get(r);
        if (x.head != null) return c == 0 ? Ui.groupText(x.head.substring(x.head.lastIndexOf('/') + 1), x.head.contains("/"), x.name, foldedR.contains(x.head)) : "";
        switch (c) {
          case 0: return x.name;
          case 1: return x.type;
          case 2: return x.field;
          case 3: return x.formula ? "formula" : !x.hasParts ? "\u2014" : x.query ? "query (" + x.parts.size() + ")" : x.parts.isEmpty() ? ""
              : x.parts.size() == 1 ? lastPart(nm(x.parts.get(0))) : x.parts.size() + " objects";
          default: return x.plots.isEmpty() ? "—" : x.plots.size() == 1 ? x.plots.get(0) : x.plots.size() + " plots";
        }
      }
    };
    final JTable rt = plainTable(rm);
    rt.setSelectionMode(javax.swing.ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
    rt.putClientProperty("simkit.empty", "No reports in this simulation. Create them in By object or Predefined.");
    int[] rw = {200, 110, 120, 110, 110};
    for (int i = 0; i < rw.length; i++) rt.getColumnModel().getColumn(i).setPreferredWidth(rw[i]);
    final javax.swing.table.TableCellRenderer rText0 = textCell((r, c) -> c == 0 ? java.awt.Color.BLACK : Ui.MUTED);
    final javax.swing.table.TableCellRenderer rText = (t, v, s0, f, r, c) -> treeCell(rText0.getTableCellRendererComponent(t, v, s0, f, r, c),
        repRows.get(r).head, repRows.get(r).folder, c, r, t.isRowSelected(r));
    rt.setDefaultRenderer(Object.class, rText);
    final Ui.PillCell emptyPill = new Ui.PillCell();
    emptyPill.setFont(rt.getFont());
    rt.getColumnModel().getColumn(3).setCellRenderer((t, v, s0, f, r, c) -> {   // an empty report: amber pill
      RepInfo x = repRows.get(r);
      if (x.head != null || !x.empty()) return rText.getTableCellRendererComponent(t, v, s0, f, r, c);
      emptyPill.setBackground(t.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
      emptyPill.setToolTipText("The report has no objects: tick objects on the right, or delete it.");
      return emptyPill.set("No objects", Ui.PILL_AMBER, null, null);
    });
    // plots table
    final javax.swing.table.AbstractTableModel pm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return plotRows.size(); }
      @Override public int getColumnCount() { return 2; }
      @Override public String getColumnName(int c) { return c == 0 ? "Plot" : "Curves"; }
      @Override public Object getValueAt(int r, int c) {
        PlotInfo x = plotRows.get(r);
        if (x.head != null) return c == 0 ? Ui.groupText(x.head.substring(x.head.lastIndexOf('/') + 1), x.head.contains("/"), x.name, foldedP.contains(x.head)) : "";
        return c == 0 ? x.name : String.valueOf(x.curves.size());
      }
    };
    final JTable pt = plainTable(pm);
    pt.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);
    pt.putClientProperty("simkit.empty", "No plots.");
    pt.getColumnModel().getColumn(0).setPreferredWidth(420);
    pt.getColumnModel().getColumn(1).setPreferredWidth(80);
    final javax.swing.table.TableCellRenderer pText0 = textCell((r, c) -> c == 0 ? java.awt.Color.BLACK : Ui.MUTED);
    pt.setDefaultRenderer(Object.class, (t, v, s0, f, r, c) -> treeCell(pText0.getTableCellRendererComponent(t, v, s0, f, r, c),
        plotRows.get(r).head, plotRows.get(r).folder, c, r, t.isRowSelected(r)));
    final java.awt.CardLayout leftCards = new java.awt.CardLayout(), rightCards = new java.awt.CardLayout();
    final JPanel left = new JPanel(leftCards), right = new JPanel(rightCards);
    left.add(plainScroll(rt, 560, 360), "reports");
    left.add(plainScroll(pt, 560, 360), "plots");

    // plot detail: curves in order
    final javax.swing.DefaultListModel<Object> curves = new javax.swing.DefaultListModel<>();
    final List<Object> curvesStart = new ArrayList<>();
    final javax.swing.JList<Object> cl = new javax.swing.JList<>(curves);
    cl.setCellRenderer((list, v, i, s, f) -> {
      JLabel l = new JLabel(nm(v));
      l.setOpaque(true);
      l.setBorder(BorderFactory.createEmptyBorder(3, 8, 3, 8));
      l.setBackground(s ? Ui.SEL : java.awt.Color.WHITE);
      return l;
    });
    final JButton addCurves = new JButton("Add reports…"), remove = new JButton("Remove");
    final Runnable plotChanged = changed;
    remove.addActionListener(e -> { for (Object o : cl.getSelectedValuesList()) curves.removeElement(o); plotChanged.run(); });
    JPanel cbtn = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    for (JButton b : new JButton[] {addCurves, remove}) cbtn.add(b);
    JPanel plotDetail = new JPanel(new BorderLayout(0, 6));
    plotDetail.add(cbtn, BorderLayout.NORTH);
    plotDetail.add(plainScroll(cl, 380, 300), BorderLayout.CENTER);
    right.add(sel.panel, "reports");
    right.add(plotDetail, "plots");

    final List<RepInfo> picked = new ArrayList<>();
    final PlotInfo[] plotPicked = {null};
    final Runnable showRep = () -> {
      picked.clear();
      for (int r : rt.getSelectedRows()) if (repRows.get(r).head == null) picked.add(repRows.get(r));
      Map<Object, Integer> st = new IdentityHashMap<>();
      boolean canEdit = !picked.isEmpty();
      String type = null;
      for (RepInfo x : picked) {
        canEdit &= !x.formula && !x.query;
        type = type == null ? x.type : type.equals(x.type) ? type : "";
        for (Object o : x.parts) st.merge(o, 1, Integer::sum);
      }
      for (Map.Entry<Object, Integer> e : st.entrySet()) e.setValue(e.getValue() == picked.size() ? 2 : 1);
      final String ty = type == null ? "" : type;
      final Set<String> needs = new HashSet<>();
      for (RepInfo x : picked) if (!x.need.isEmpty()) needs.add(x.need);
      sel.why = x -> notFit(ty, needs, x);
      sel.set(data[0].targets, st, canEdit);
      head.setText(picked.isEmpty() ? "Select a report on the left" : picked.size() == 1 ? picked.get(0).name : plural(picked.size(), "report", "reports") + " selected");
      String n0 = "";
      if (picked.size() == 1 && picked.get(0).formula) n0 = "A formula report has no objects.";
      else if (picked.size() == 1 && picked.get(0).query) n0 = "Objects set by a query in STAR-CCM+: edit them there.";
      else if (!canEdit && !picked.isEmpty()) n0 = "Formula and query reports in the selection: their objects cannot be edited here.";
      else if (picked.size() > 1) n0 = "A dash marks an object of some of the reports only.";
      note.setText(n0.isEmpty() ? " " : n0);
      note.setForeground(picked.size() > 1 && canEdit ? Ui.MUTED : Ui.AMBER);
      plotSel.setEnabled(!picked.isEmpty());
      changed.run();
    };
    final Runnable showPlot = () -> {
      int r = pt.getSelectedRow();
      plotPicked[0] = r < 0 || plotRows.get(r).head != null ? null : plotRows.get(r);
      curves.clear();
      curvesStart.clear();
      if (plotPicked[0] != null) { for (Object m : plotPicked[0].monitors) curves.addElement(m); curvesStart.addAll(plotPicked[0].monitors); }
      head.setText(plotPicked[0] == null ? "Select a plot on the left" : "Plot " + plotPicked[0].name);
      note.setText(" ");
      for (JButton b : new JButton[] {addCurves, remove}) b.setEnabled(plotPicked[0] != null);
      changed.run();
    };
    sel.changed = () -> {
      int empty = 0;
      Set<Object> rem = sel.removes(), add = sel.adds();
      for (RepInfo x : picked) {
        int left0 = 0;
        for (Object o : x.parts) if (!rem.contains(o)) left0++;
        if (left0 == 0 && add.isEmpty() && !x.parts.isEmpty()) empty++;
      }
      if (empty > 0) { note.setText(empty == 1 && picked.size() == 1 ? "The report will have no objects." : plural(empty, "report", "reports") + " will have no objects."); note.setForeground(Ui.AMBER); }
      changed.run();
    };
    rt.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showRep.run(); });
    // Delete: right-click menu or the Delete key, after a confirmation that lists what goes
    // delete of reports: a report used by a report outside the list (or by a field function) is kept
    final java.util.function.BiConsumer<List<RepInfo>, String> delList = (list, folder) -> {
      if (list.isEmpty() || p.exec == null) return;
      final List<Object> go = new ArrayList<>();
      List<String> kept = new ArrayList<>();
      int mons = 0, crits = 0;
      Set<String> plots = new TreeSet<>();
      Set<String> going = new HashSet<>();
      for (RepInfo x : list) going.add(x.name);
      for (boolean again = true; again; ) {   // a kept report keeps the reports it uses
        again = false;
        for (RepInfo x : list) {
          if (!going.contains(x.name)) continue;
          for (String u : x.usedBy) if (!going.contains(u)) { going.remove(x.name); again = true; break; }
        }
      }
      for (RepInfo x : list) {
        if (!going.contains(x.name)) {
          List<String> out = new ArrayList<>();
          for (String u : x.usedBy) if (!going.contains(u)) out.add(u);
          kept.add(x.name + " (used by " + String.join(", ", out) + ")");
          continue;
        }
        go.add(x.report);
        if (x.monitor != null) mons++;
        crits += x.criteria;
        plots.addAll(x.plots);
      }
      String what = plural(go.size(), "report", "reports") + (mons > 0 ? ", " + plural(mons, "monitor", "monitors") : "")
          + (crits > 0 ? ", " + plural(crits, "stopping criterion", "stopping criteria") : "");
      String text = (go.isEmpty() ? "Nothing to delete." : "Deletes " + what + "." + (plots.isEmpty() ? "" : " The curves are taken out of "
          + (plots.size() == 1 ? "the plot " : plots.size() + " plots: ") + String.join(", ", plots) + "; a plot left without curves is deleted."))
          + (kept.isEmpty() ? "" : "\nKept, because other reports or field functions use them: " + String.join("; ", kept) + ".")
          + (go.isEmpty() ? "" : "\nThis cannot be undone.");
      String title = folder != null ? "Delete reports in " + folder.replace("/", " / ") : go.isEmpty() ? "Delete reports" : "Delete " + plural(go.size(), "report", "reports");
      if (!confirmDelete(title, text, !go.isEmpty())) return;
      p.exec.accept(() -> deleteReports(go) + (folder == null ? "" : pruneFolder(sim.getReportManager(), folder) + pruneFolder(sim.getMonitorManager(), folder)));
    };
    final Runnable delReports = () -> delList.accept(new ArrayList<>(picked), null);
    final java.util.function.Consumer<String> delPlotFolder = folder -> {
      final List<Object> go = new ArrayList<>();
      List<String> names = new ArrayList<>();
      for (PlotInfo x : data[0].plotList) if (x.folder.equals(folder) || x.folder.startsWith(folder + "/")) { go.add(x.plot); names.add(x.name); }
      if (go.isEmpty() || p.exec == null) return;
      if (!confirmDelete("Delete plots in " + folder.replace("/", " / "), "Deletes " + plural(go.size(), "plot", "plots") + ": " + String.join(", ", names)
          + ". Their monitors and reports are kept.\nThis cannot be undone.", true)) return;
      p.exec.accept(() -> deletePlots(go) + pruneFolder(sim.getPlotManager(), folder));
    };
    final Runnable delPlots = () -> {
      if (plotPicked[0] == null || p.exec == null) return;
      final Object plot = plotPicked[0].plot;
      if (!confirmDelete("Delete plot", "Deletes the plot " + plotPicked[0].name + ". Its monitors and reports are kept.\nThis cannot be undone.", true)) return;
      p.exec.accept(() -> deletePlots(Collections.singletonList(plot)));
    };
    final Runnable renameSel = () -> {   // one report or plot; the new name must be free among its kind
      if (p.exec == null) return;
      final Object o;
      final String cur;
      final Set<String> taken = new HashSet<>();
      if (plotsView[0]) {
        if (plotPicked[0] == null) return;
        o = plotPicked[0].plot;
        cur = plotPicked[0].name;
        for (PlotInfo x : data[0].plotList) taken.add(x.name);
      } else {
        if (picked.size() != 1) return;
        o = picked.get(0).report;
        cur = picked.get(0).name;
        for (RepInfo x : data[0].reps) taken.add(x.name);
      }
      taken.remove(cur);
      final JTextField f = new JTextField(cur, 32);
      f.selectAll();
      JPanel b = new JPanel(new BorderLayout(0, 6));
      b.add(f, BorderLayout.NORTH);
      if (!plotsView[0]) b.add(Ui.muted("Expressions that use ${" + cur + "} and the monitor of the report follow."), BorderLayout.SOUTH);
      javax.swing.SwingUtilities.invokeLater(f::requestFocusInWindow);
      boolean ok = Ui.sheet(plotsView[0] ? "Rename plot" : "Rename report", cur, b, Ui.primary("Rename"), () -> {
        String n = f.getText().trim();
        if (n.isEmpty()) return "Enter a name.";
        if (n.contains("/") || n.contains("\\")) return "/ and \\ are not allowed.";
        if (taken.contains(n)) return "'" + n + "' is the name of another " + (plotsView[0] ? "plot." : "report.");
        return null;
      });
      final String nn = f.getText().trim();
      if (!ok || nn.equals(cur)) return;
      p.exec.accept(() -> renameObject(o, nn));
    };
    for (final JTable tb : new JTable[] {rt, pt}) {
      final Runnable del = tb == rt ? delReports : delPlots;
      tb.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) { menu(e); }
        @Override public void mouseReleased(java.awt.event.MouseEvent e) { menu(e); }
        void menu(java.awt.event.MouseEvent e) {
          if (!e.isPopupTrigger()) return;
          int r = tb.rowAtPoint(e.getPoint());
          if (r < 0) return;
          final String head = tb == rt ? repRows.get(r).head : plotRows.get(r).head;
          if (head != null) {   // a folder: delete everything in it and its sub-folders
            javax.swing.JPopupMenu hm = new javax.swing.JPopupMenu();
            String label = head.substring(head.lastIndexOf('/') + 1);
            javax.swing.JMenuItem all = new javax.swing.JMenuItem((tb == rt ? "Delete all reports in " : "Delete all plots in ") + label + "…");
            all.addActionListener(a -> {
              if (tb == pt) { delPlotFolder.accept(head); return; }
              List<RepInfo> in = new ArrayList<>();
              for (RepInfo x : data[0].reps) if (x.folder.equals(head) || x.folder.startsWith(head + "/")) in.add(x);
              delList.accept(in, head);
            });
            hm.add(all);
            hm.show(tb, e.getX(), e.getY());
            return;
          }
          if (!tb.isRowSelected(r)) tb.setRowSelectionInterval(r, r);
          javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
          javax.swing.JMenuItem d = new javax.swing.JMenuItem(tb == rt ? (tb.getSelectedRowCount() == 1 ? "Delete report\u2026" : "Delete "
              + tb.getSelectedRowCount() + " reports\u2026") : "Delete plot\u2026");
          d.addActionListener(a -> del.run());
          javax.swing.JMenuItem rn = new javax.swing.JMenuItem(tb == rt ? "Rename report…   F2" : "Rename plot…   F2");
          rn.setEnabled(tb.getSelectedRowCount() == 1);
          rn.addActionListener(a -> renameSel.run());
          m.add(rn);
          m.add(d);
          if (tb == rt) {
            javax.swing.JMenuItem ps = new javax.swing.JMenuItem("Plot selected\u2026");
            ps.addActionListener(a -> plotSel.doClick());
            m.add(ps);
          }
          m.show(tb, e.getX(), e.getY());
        }
      });
      tb.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("F2"), "simkitRename");
      tb.getActionMap().put("simkitRename", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { renameSel.run(); }
      });
      tb.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("DELETE"), "simkitDelete");
      tb.getActionMap().put("simkitDelete", new javax.swing.AbstractAction() {
        private static final long serialVersionUID = 1L;
        @Override public void actionPerformed(java.awt.event.ActionEvent e) { del.run(); }
      });
    }
    pt.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showPlot.run(); });
    addCurves.addActionListener(e -> {
      List<RepInfo> choice = pickReports(data[0].reps);
      for (RepInfo x : choice) {
        Object m = x.monitor != null ? x.monitor : x.report;   // a report without monitor gets one at Apply
        if (!curves.contains(m)) curves.addElement(m);
      }
      plotChanged.run();
    });

    final Runnable fillRows = () -> {
      String q = find.getText().trim().toLowerCase(Locale.ROOT);
      Set<String> keepR = new HashSet<>();
      for (RepInfo x : picked) keepR.add(x.name);
      String keepP = plotPicked[0] == null ? null : plotPicked[0].name;
      repRows.clear();
      int nEmpty = 0;
      for (RepInfo x : data[0].reps) if (x.empty()) nEmpty++;
      onlyEmpty.setText("No objects (" + nEmpty + ")");
      onlyEmpty.setVisible(nEmpty > 0 && !plotsView[0]);
      if (nEmpty == 0) onlyEmpty.setSelected(false);
      List<RepInfo> rs = new ArrayList<>();
      for (RepInfo x : data[0].reps) {
        if (onlyEmpty.isSelected() && !x.empty()) continue;
        if (q.isEmpty() || (x.name + " " + x.type + " " + x.field).toLowerCase(Locale.ROOT).contains(q)) rs.add(x);
      }
      // the folders of the tree as headings; a search or a filter shows them unfolded
      boolean open = !q.isEmpty() || onlyEmpty.isSelected();
      for (Object[] t : treeRows(rs, x -> ((RepInfo) x).folder, open ? Collections.emptySet() : foldedR, n0 -> plural(n0, "report", "reports"))) {
        if (t[1] != null) { RepInfo h = new RepInfo(); h.head = (String) t[1]; h.name = (String) t[2]; h.folder = h.head; repRows.add(h); }
        else repRows.add((RepInfo) t[0]);
      }
      plotRows.clear();
      List<PlotInfo> ps = new ArrayList<>();
      for (PlotInfo x : data[0].plotList) if (q.isEmpty() || x.name.toLowerCase(Locale.ROOT).contains(q)) ps.add(x);
      for (Object[] t : treeRows(ps, x -> ((PlotInfo) x).folder, q.isEmpty() ? foldedP : Collections.emptySet(), n0 -> plural(n0, "plot", "plots"))) {
        if (t[1] != null) { PlotInfo h = new PlotInfo(); h.head = (String) t[1]; h.name = (String) t[2]; h.folder = h.head; plotRows.add(h); }
        else plotRows.add((PlotInfo) t[0]);
      }
      rm.fireTableDataChanged();
      pm.fireTableDataChanged();
      for (int i = 0; i < repRows.size(); i++) rt.setRowHeight(i, repRows.get(i).head == null ? 24 : repRows.get(i).head.contains("/") ? Ui.SUB_H : Ui.GROUP_H);
      for (int i = 0; i < plotRows.size(); i++) pt.setRowHeight(i, plotRows.get(i).head == null ? 24 : plotRows.get(i).head.contains("/") ? Ui.SUB_H : Ui.GROUP_H);
      for (int i = 0; i < repRows.size(); i++) if (keepR.contains(repRows.get(i).name)) rt.addRowSelectionInterval(i, i);
      for (int i = 0; i < plotRows.size(); i++) if (plotRows.get(i).name.equals(keepP)) pt.setRowSelectionInterval(i, i);
      if (plotsView[0]) showPlot.run(); else showRep.run();
    };
    // a click on a folder heading folds it; the selection made before the click is kept
    for (final JTable tb : new JTable[] {rt, pt}) {
      final java.awt.event.MouseListener[] own = tb.getMouseListeners();
      final Set<String> before = new HashSet<>();
      for (java.awt.event.MouseListener l : own) tb.removeMouseListener(l);
      tb.addMouseListener(new java.awt.event.MouseAdapter() {
        @Override public void mousePressed(java.awt.event.MouseEvent e) {
          before.clear();
          for (RepInfo x : picked) before.add(x.name);
          if (plotPicked[0] != null) before.add(plotPicked[0].name);
          int r = tb.rowAtPoint(e.getPoint());
          String h = r < 0 ? null : tb == rt ? repRows.get(r).head : plotRows.get(r).head;
          if (h == null || !javax.swing.SwingUtilities.isLeftMouseButton(e)) return;
          Set<String> f = tb == rt ? foldedR : foldedP;
          if (!f.remove(h)) f.add(h);
          e.consume();
          javax.swing.SwingUtilities.invokeLater(() -> {
            fillRows.run();
            for (int i = 0; i < repRows.size(); i++) if (tb == rt && repRows.get(i).head == null && before.contains(repRows.get(i).name)) rt.addRowSelectionInterval(i, i);
            for (int i = 0; i < plotRows.size(); i++) if (tb == pt && plotRows.get(i).head == null && before.contains(plotRows.get(i).name)) pt.setRowSelectionInterval(i, i);
          });
        }
      });
      for (java.awt.event.MouseListener l : own) tb.addMouseListener(l);
    }
    find.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { fillRows.run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { fillRows.run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { fillRows.run(); }
    });

    // Reports | Plots
    onlyEmpty.addActionListener(e -> fillRows.run());
    final javax.swing.JToggleButton vr = Ui.chip("Reports"), vp = Ui.chip("Plots");
    javax.swing.ButtonGroup vg = new javax.swing.ButtonGroup();
    vg.add(vr);
    vg.add(vp);
    vr.setSelected(true);
    final Runnable switchView = () -> {
      leftCards.show(left, plotsView[0] ? "plots" : "reports");
      rightCards.show(right, plotsView[0] ? "plots" : "reports");
      find.setText("");
      plotSel.setVisible(!plotsView[0]);
      fillRows.run();
      if (plotsView[0]) showPlot.run(); else showRep.run();
    };
    vr.addActionListener(e -> { plotsView[0] = false; switchView.run(); });
    vp.addActionListener(e -> { plotsView[0] = true; switchView.run(); });
    undo.setToolTipText("Puts back the objects or curves as they were before the last change");
    undo.addActionListener(e -> {
      final Runnable u = lastUndo;
      if (u == null || p.exec == null) return;
      final String what = lastUndoText;
      lastUndo = null;
      p.exec.accept(() -> { u.run(); log.line("  undo: " + what); return "Undone: " + what + "."; });
    });
    plotSel.addActionListener(e -> {
      final List<Object> reps = new ArrayList<>();
      for (RepInfo x : picked) reps.add(x.report);
      final Object[] choice = plotDialog(data[0].plotList, reps.size());
      if (choice == null || p.exec == null) return;
      p.exec.accept(() -> plotSelected(reps, (String) choice[0], (String) choice[1], choice[2]));
    });

    JPanel top = new JPanel(new BorderLayout());
    JPanel tl = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    tl.add(vr);
    tl.add(vp);
    tl.add(javax.swing.Box.createHorizontalStrut(10));
    tl.add(find);
    tl.add(onlyEmpty);
    tl.add(javax.swing.Box.createHorizontalStrut(10));
    tl.add(plotSel);
    top.add(tl, BorderLayout.WEST);
    top.add(undo, BorderLayout.EAST);
    JPanel rhead = new JPanel(new BorderLayout(0, 2));
    rhead.add(head, BorderLayout.NORTH);
    rhead.add(note, BorderLayout.SOUTH);
    JPanel rightAll = new JPanel(new BorderLayout(0, 8));
    rightAll.add(rhead, BorderLayout.NORTH);
    rightAll.add(right, BorderLayout.CENTER);
    JPanel mid = new JPanel(new BorderLayout(16, 0));
    mid.add(left, BorderLayout.CENTER);
    mid.add(rightAll, BorderLayout.EAST);
    p.panel.setLayout(new BorderLayout(0, 10));
    p.panel.add(top, BorderLayout.NORTH);
    p.panel.add(mid, BorderLayout.CENTER);
    p.panel.add(Ui.muted("<html>Ticks set the objects of the selected reports; Shift+click ticks a range, Space ticks the selected rows. "
        + "Removing an object or a curve changes only that list. Right-click: Rename (F2), Delete (Delete key, after a confirmation).</html>"), BorderLayout.SOUTH);
    p.focus = rt;

    p.label = () -> {
      undo.setVisible(lastUndo != null);
      if (plotsView[0]) {
        if (plotPicked[0] == null) return null;
        List<Object> nowL = Collections.list(curves.elements());
        int a = 0, r = 0;
        for (Object o : nowL) if (!curvesStart.contains(o)) a++;
        for (Object o : curvesStart) if (!nowL.contains(o)) r++;
        return a + r == 0 ? null : "Apply: " + (a > 0 ? "+" + plural(a, "curve", "curves") : "") + (a > 0 && r > 0 ? ", " : "")
            + (r > 0 ? "−" + plural(r, "curve", "curves") : "");
      }
      if (picked.isEmpty() || !sel.editable) return null;
      int a = sel.adds().size(), r = sel.removes().size();
      if (a + r == 0) return null;
      return "Apply: " + (a > 0 ? "+" + plural(a, "object", "objects") : "") + (a > 0 && r > 0 ? ", " : "") + (r > 0 ? "−" + plural(r, "object", "objects") : "");
    };
    p.job = () -> {
      if (plotsView[0]) {
        if (plotPicked[0] == null) return null;
        final Object plot = plotPicked[0].plot;
        final List<Object> items = Collections.list(curves.elements());
        return () -> {
          List<Object> mons = new ArrayList<>();
          for (Object o : items) mons.add(o instanceof Monitor ? o : monitorFor(o));
          return applyCurves(plot, mons);
        };
      }
      final List<Object> reps = new ArrayList<>();
      for (RepInfo x : picked) reps.add(x.report);
      final Set<Object> add = sel.adds(), rem = sel.removes();
      final List<Object> order = sel.order();
      return reps.isEmpty() ? null : () -> applyObjects(reps, add, rem, order);
    };
    p.reload = fillRows;
    fillRows.run();
    return p;
  }

  /** Confirmation of a deletion. Returns true on Delete. Swing thread. */
  boolean confirmDelete(String title, String text, boolean canDelete) {
    JLabel l = new JLabel("<html><div style='width:420px'>" + Html.esc(text).replace("\n", "<br><br>") + "</div></html>");
    if (!canDelete) { JOptionPane.showMessageDialog(Ui.owner(), l, title, JOptionPane.INFORMATION_MESSAGE); return false; }
    JButton ok = Ui.primary("Delete");
    ok.setBackground(new java.awt.Color(0xB4, 0x23, 0x18));
    return Ui.sheet(title, "", l, ok, null);
  }

  /** Dialog to pick reports, with a filter. Returns the ticked ones (empty on Cancel). Swing thread. */
  List<RepInfo> pickReports(List<RepInfo> reps) {
    final List<RepInfo> shown = new ArrayList<>(reps);
    final Set<RepInfo> on = new HashSet<>();
    final javax.swing.table.AbstractTableModel m = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return shown.size(); }
      @Override public int getColumnCount() { return 3; }
      @Override public String getColumnName(int c) { return new String[] {"", "Report", "Type"}[c]; }
      @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int c) { return c == 0; }
      @Override public Object getValueAt(int r, int c) { RepInfo x = shown.get(r); return c == 0 ? on.contains(x) : c == 1 ? x.name : x.type; }
      @Override public void setValueAt(Object v, int r, int c) { if (Boolean.TRUE.equals(v)) on.add(shown.get(r)); else on.remove(shown.get(r)); }
    };
    JTable t = plainTable(m);
    t.getColumnModel().getColumn(0).setMaxWidth(28);
    t.getColumnModel().getColumn(1).setPreferredWidth(280);
    spaceToggles(t);
    final JTextField f = Ui.hintField("", "Filter reports", 18);
    f.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      void run() {
        String q = f.getText().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        for (RepInfo x : reps) if (q.isEmpty() || (x.name + " " + x.type).toLowerCase(Locale.ROOT).contains(q)) shown.add(x);
        m.fireTableDataChanged();
      }
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { run(); }
    });
    JPanel body = new JPanel(new BorderLayout(0, 6));
    body.add(f, BorderLayout.NORTH);
    body.add(plainScroll(t, 420, 300), BorderLayout.CENTER);
    boolean ok = Ui.sheet("Add reports", "Their monitors become curves of the plot.", body, Ui.primary("Add"), null);
    List<RepInfo> out = new ArrayList<>();
    if (ok) for (RepInfo x : reps) if (on.contains(x)) out.add(x);
    return out;
  }

  /** Plot selected... dialog. Returns {mode, name, target plot} or null on Cancel. Swing thread. */
  Object[] plotDialog(List<PlotInfo> plots, int n) {
    final javax.swing.JRadioButton one = new javax.swing.JRadioButton("One plot", true), perQ = new javax.swing.JRadioButton("One plot per quantity and statistic"),
        perO = new javax.swing.JRadioButton("One plot per object"), add = new javax.swing.JRadioButton("Add to plot");
    javax.swing.ButtonGroup g = new javax.swing.ButtonGroup();
    for (javax.swing.JRadioButton b : new javax.swing.JRadioButton[] {one, perQ, perO, add}) g.add(b);
    final JTextField name = Ui.hintField("", "Plot name", 18);
    final JComboBox<String> target = new JComboBox<>();
    for (PlotInfo x : plots) target.addItem(x.name);
    add.setEnabled(!plots.isEmpty());
    target.setEnabled(false);
    one.addActionListener(e -> { name.setEnabled(true); target.setEnabled(false); });
    for (javax.swing.JRadioButton b : new javax.swing.JRadioButton[] {perQ, perO}) b.addActionListener(e -> { name.setEnabled(false); target.setEnabled(false); });
    add.addActionListener(e -> { name.setEnabled(false); target.setEnabled(true); });
    JPanel body = new JPanel(new java.awt.GridBagLayout());
    java.awt.GridBagConstraints c = new java.awt.GridBagConstraints();
    c.anchor = java.awt.GridBagConstraints.WEST;
    c.insets = new java.awt.Insets(3, 0, 3, 10);
    Object[][] rows = {{one, name}, {perQ, null}, {perO, null}, {add, target}};
    for (int i = 0; i < rows.length; i++) {
      c.gridy = i;
      c.gridx = 0;
      body.add((java.awt.Component) rows[i][0], c);
      if (rows[i][1] != null) { c.gridx = 1; body.add((java.awt.Component) rows[i][1], c); }
    }
    final Object[] out = {null};
    boolean ok = Ui.sheet("Plot selected", plural(n, "report", "reports") + ". A report without monitor gets one. An existing plot of the same name gets the curves.",
        body, Ui.primary("Plot"), () -> one.isSelected() && name.getText().trim().isEmpty() ? "Enter the plot name." : null);
    if (!ok) return null;
    String mode = one.isSelected() ? "one" : perQ.isSelected() ? "quantity" : perO.isSelected() ? "object" : "add";
    Object tp = null;
    if (add.isSelected() && target.getSelectedIndex() >= 0) tp = plots.get(target.getSelectedIndex()).plot;
    return new Object[] {mode, name.getText().trim(), tp};
  }

  /** A page of the Reports window. label is the main button text, or null when there is nothing to do. job runs
   *  on the Swing thread and returns the work for the worker thread. reload runs after the data are read again. */
  static final class Page {
    final JPanel panel = new JPanel(new BorderLayout());
    java.util.function.Supplier<String> label = () -> null;
    java.util.function.Supplier<java.util.function.Supplier<String>> job = () -> null;
    Runnable reload = () -> { };
    java.awt.Component focus;
    /** Runs work in the worker thread of the window, then reads the data again (set by reportsMain). */
    java.util.function.Consumer<java.util.function.Supplier<String>> exec;
  }

  /** A table for the Reports window. The client property "simkit.empty" holds the text shown when there is no row. */
  static JTable plainTable(javax.swing.table.TableModel m) {
    final JTable t = new JTable(m) {
      private static final long serialVersionUID = 1L;
      @Override protected void paintComponent(java.awt.Graphics g) {
        super.paintComponent(g);
        Object e = getClientProperty("simkit.empty");
        if (getRowCount() == 0 && e != null) {
          java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
          g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
          g2.setColor(Ui.MUTED);
          g2.setFont(getFont());
          java.awt.FontMetrics fm = g2.getFontMetrics();
          java.awt.Rectangle v = getVisibleRect();
          String s = String.valueOf(e);
          g2.drawString(s, v.x + Math.max(8, (v.width - fm.stringWidth(s)) / 2), v.y + Math.max(fm.getAscent() + 8, v.height / 2));
          g2.dispose();
        }
      }
    };
    final int h = Math.max(24, t.getFontMetrics(t.getFont()).getHeight() + 8);
    t.setRowHeight(h);
    t.setShowVerticalLines(false);
    t.setShowHorizontalLines(true);
    t.setGridColor(Ui.RULE);
    t.setIntercellSpacing(new java.awt.Dimension(0, 1));
    t.setFillsViewportHeight(true);
    t.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);
    t.setSelectionBackground(Ui.SEL);
    t.setSelectionForeground(java.awt.Color.BLACK);
    t.getTableHeader().setReorderingAllowed(false);
    final JLabel hl = new JLabel();
    hl.setOpaque(true);
    hl.setBackground(Ui.BAND);
    hl.setForeground(Ui.MUTED);
    hl.setFont(t.getFont().deriveFont(Font.PLAIN, t.getFont().getSize2D() - 1f));
    int pad = Math.max(2, (h + 2 - hl.getFontMetrics(hl.getFont()).getHeight()) / 2);
    hl.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Ui.RULE), BorderFactory.createEmptyBorder(pad, 8, pad - 1, 8)));
    t.getTableHeader().setDefaultRenderer((tb, v, s, f, r, c) -> { hl.setText(v == null ? "" : String.valueOf(v)); return hl; });
    return t;
  }

  static JScrollPane plainScroll(java.awt.Component c, int w, int h) {
    JScrollPane s = new JScrollPane(c);
    s.getViewport().setBackground(java.awt.Color.WHITE);
    s.setBorder(BorderFactory.createLineBorder(Ui.RULE));
    s.getVerticalScrollBar().setUnitIncrement(16);
    s.setPreferredSize(new java.awt.Dimension(w, h));
    return s;
  }

  /** A text cell renderer for the Reports tables, with the background of the row selection. */
  /** Rows of a list in the folders of the tree: {object, null, null} or a heading {null, folder path, count text}.
   *  Objects are sorted folder by folder (treeKey). No heading when no object is in a folder. A folded folder hides
   *  its objects and sub-folders. */
  static List<Object[]> treeRows(List<?> objs, java.util.function.Function<Object, String> folderOf, Set<String> folded,
      java.util.function.IntFunction<String> count) {
    List<Object[]> out = new ArrayList<>();
    Map<String, Integer> n = new HashMap<>();
    for (Object o : objs) {
      String f = folderOf.apply(o);
      for (String p = f; !p.isEmpty(); p = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : "") n.merge(p, 1, Integer::sum);
    }
    Set<String> shown = new HashSet<>();
    for (Object o : objs) {
      String f = folderOf.apply(o);
      boolean hidden = false;
      String[] parts = f.isEmpty() ? new String[0] : f.split("/");
      String p = "";
      for (String part : parts) {
        p = p.isEmpty() ? part : p + "/" + part;
        if (hidden) break;
        if (shown.add(p)) out.add(new Object[] {null, p, count.apply(n.get(p))});
        hidden = folded.contains(p);
      }
      if (!hidden) out.add(new Object[] {o, null, null});
    }
    return out;
  }

  /** Style of a cell of a tree table: a heading band per folder level, objects indented under their folder. */
  static java.awt.Component treeCell(java.awt.Component k, String head, String folder, int c, int r, boolean sel) {
    int depth = folder == null || folder.isEmpty() ? 0 : folder.split("/").length;
    if (head != null) {
      boolean sub = head.contains("/");
      k.setBackground(sel ? Ui.SEL : sub ? Ui.SUB_BG : Ui.GROUP_BG);
      k.setForeground(new java.awt.Color(0x2B, 0x35, 0x42));
      if (k instanceof javax.swing.JComponent) {
        ((javax.swing.JComponent) k).setBorder(Ui.groupBorder(sub, r, c == 0 ? 8 + 14 * (depth - 1) : 8));
        ((javax.swing.JComponent) k).setToolTipText(c == 0 ? head.replace("/", " / ") : null);
      }
      return k;
    }
    if (c == 0 && depth > 0 && k instanceof javax.swing.JComponent) ((javax.swing.JComponent) k).setBorder(BorderFactory.createEmptyBorder(0, 8 + 14 * depth, 0, 8));
    return k;
  }

  static javax.swing.table.DefaultTableCellRenderer textCell(final java.util.function.BiFunction<Integer, Integer, java.awt.Color> fg) {
    return new javax.swing.table.DefaultTableCellRenderer() {
      private static final long serialVersionUID = 1L;
      @Override public java.awt.Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean f, int r, int c) {
        super.getTableCellRendererComponent(tb, v, false, false, r, c);
        setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
        setBackground(tb.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
        setForeground(fg.apply(r, c));
        setFont(tb.getFont().deriveFont(Font.PLAIN));
        String s = v == null ? "" : String.valueOf(v);
        setToolTipText(s.isEmpty() ? null : s);
        return this;
      }
    };
  }

  /** Space toggles the checkbox (column 0) of the selected row. */
  static void spaceToggles(final JTable t) {
    t.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("SPACE"), "simkit.toggle");
    t.getActionMap().put("simkit.toggle", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) {
        int r = t.getSelectedRow();
        if (r >= 0 && t.getModel().isCellEditable(r, 0)) t.getModel().setValueAt(!Boolean.TRUE.equals(t.getModel().getValueAt(r, 0)), r, 0);
      }
    });
  }

  static JLabel step(String n, String text) {
    JLabel l = new JLabel("<html><font color='#1F5FAF'>" + n + "</font>&nbsp;&nbsp;" + Html.esc(text) + "</html>");
    l.setFont(l.getFont().deriveFont(Font.BOLD, l.getFont().getSize2D() + 1f));
    l.setAlignmentX(0f);
    return l;
  }

  static String plural(int n, String one, String many) { return n + " " + (n == 1 ? one : many); }

  /** Set by reportsMain so the pages can reach the action. Assumes one Reports window at a time. */
  ReportsAct reportsAct;

  /** The Reports window, built on the Swing thread. The main button acts on the open tab. */
  Boolean reportsMain(final ReportsData[] data, final ObjNames names, final List<ObjQty> qs, final List<ObjQty> others,
      final List<ObjTarget> objs, final ReportsAct act, final java.util.function.Supplier<ReportsData> reload, String simTitle) {
    final JButton go = Ui.primary("Create reports");
    go.putClientProperty("simkit.stay", Boolean.TRUE);
    final JLabel done = new JLabel(" "), counts = Ui.muted(" ");
    go.putClientProperty("simkit.status", done);
    final Runnable[] update = {null};
    final boolean[] busy = {false};
    reportsAct = act;
    final Runnable changed = () -> {
      if (update[0] == null) return;
      if (!busy[0]) done.setText(" ");
      update[0].run();
    };
    final Page std = stdPageOf(data, changed);
    final Page obj = objPage(data, names, qs, others, objs, changed);
    final Page man = managePage(data, changed);
    final Page[] pages = {man, obj, std};
    final String[] titles = {"Existing", "By object", "Predefined"};
    final String[] idle = {"Apply", "Create reports", "Create reports"};
    final String[] idleTip = {"Change the objects of a report or the curves of a plot.", "Select a quantity, a statistic and an object.",
        "Select a report to create."};
    final JLabel renameNote = new JLabel(" ");
    renameNote.setForeground(Ui.AMBER);
    final JButton renameLink = Ui.link("Fix in Names\u2026");
    renameLink.setToolTipText("Closes Reports and opens Names on Reports and plots.");
    final JPanel renameRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
    renameRow.add(renameNote);
    renameRow.add(renameLink);
    final List<java.util.function.Consumer<java.util.function.Supplier<String>>> run = new ArrayList<>();
    final int[] cur = {0};
    final JPanel cards = new JPanel(new java.awt.CardLayout());
    for (int i = 0; i < pages.length; i++) cards.add(pages[i].panel, titles[i]);
    final List<JButton> tabs = new ArrayList<>();
    JPanel tabRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    for (int i = 0; i < titles.length; i++) {
      final int k = i;
      JButton t = Ui.tab(titles[i]);
      t.addActionListener(e -> {
        cur[0] = k;
        ((java.awt.CardLayout) cards.getLayout()).show(cards, titles[k]);
        done.setText(" ");
        update[0].run();
        if (pages[k].focus != null) pages[k].focus.requestFocusInWindow();
      });
      tabs.add(t);
      tabRow.add(t);
    }
    update[0] = () -> {
      ReportsData d = data[0];
      int nr = d.obj.renames.size();
      renameRow.setVisible(nr > 0);
      renameNote.setText(plural(nr, "report does", "reports do") + " not follow the naming rule.");
      renameLink.setEnabled(!busy[0]);
      for (int i = 0; i < tabs.size(); i++) Ui.tabOn(tabs.get(i), i == cur[0]);
      counts.setText(plural(d.reports, "report", "reports") + "  ·  " + plural(d.monitors, "monitor", "monitors") + "  ·  "
          + plural(d.plots, "plot", "plots"));
      String l = pages[cur[0]].label.get();
      go.setText(l == null ? idle[cur[0]] : l);
      go.setToolTipText(l == null ? idleTip[cur[0]] : null);
      go.setEnabled(l != null && !busy[0]);
    };
    run.add(job -> {
      busy[0] = true;
      go.setEnabled(false);
      for (JButton t : tabs) t.setEnabled(false);
      done.setForeground(Ui.MUTED);
      done.setText("Working…");
      final Set<String> treeBefore = Ui.treeState();   // expanded nodes of the STAR-CCM+ tree, folded back after
      Thread w = new Thread(() -> {
        String m;
        ReportsData nd;
        Set<Object> plotsBefore = Collections.newSetFromMap(new IdentityHashMap<>());
        try { plotsBefore.addAll(sim.getPlotManager().getObjects()); } catch (Throwable t) { /* none */ }
        try { m = job.get(); } catch (Throwable t) { m = "Failed: " + reason(t); }
        settleGui(plotsBefore, treeBefore);
        try { nd = reload.get(); } catch (Throwable t) { nd = data[0]; }
        final String msg = m;
        final ReportsData fd = nd;
        javax.swing.SwingUtilities.invokeLater(() -> {
          data[0] = fd;
          for (Page p : pages) p.reload.run();
          busy[0] = false;
          for (JButton t : tabs) t.setEnabled(true);
          done.setForeground(msg.startsWith("Failed") ? Ui.RED : Ui.GREEN);
          done.setText(msg);
          update[0].run();
        });
      }, "SimKit reports");
      w.setDaemon(true);
      w.start();
    });
    for (Page pg : pages) pg.exec = job -> run.get(0).accept(job);
    if (data[0].reps.isEmpty()) cur[0] = 2;   // a simulation without reports opens on Standard
    go.addActionListener(e -> {
      final java.util.function.Supplier<String> job = pages[cur[0]].job.get();
      if (job != null) run.get(0).accept(job);
    });
    renameLink.addActionListener(e -> {
      openNamesNext = true;
      java.awt.Window w = javax.swing.SwingUtilities.getWindowAncestor(renameLink);
      if (w != null) w.dispose();
    });
    JPanel top = new JPanel(new BorderLayout());
    top.add(tabRow, BorderLayout.WEST);
    top.add(counts, BorderLayout.EAST);
    top.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Ui.RULE));
    JPanel north = new JPanel(new BorderLayout(0, 8));
    north.add(top, BorderLayout.NORTH);
    north.add(renameRow, BorderLayout.CENTER);
    JPanel body = new JPanel(new BorderLayout(0, 12));
    body.add(north, BorderLayout.NORTH);
    body.add(cards, BorderLayout.CENTER);
    ((java.awt.CardLayout) cards.getLayout()).show(cards, titles[cur[0]]);
    update[0].run();
    final Page first = pages[cur[0]];
    if (first.focus != null) javax.swing.SwingUtilities.invokeLater(() -> first.focus.requestFocusInWindow());
    return Ui.sheet("Reports", simTitle, body, go, null);
  }

  /** The Standard page of the Reports window. */
  Page stdPageOf(final ReportsData[] data, final Runnable changed) {
    final Page p = new Page();
    final Runnable build = () -> {
      p.panel.removeAll();
      p.panel.add(stdPage(data[0].std, data[0].every, changed, o -> {
        boolean grp = o instanceof String;
        final String g = grp ? (String) o : ((StdReport) o).def[1], row = grp ? null : ((StdReport) o).def[0];
        List<Object> all = grp ? setReports(g) : rowReports(row);
        List<Object> go = deletable(all);
        List<String> kept = new ArrayList<>();
        for (Object[] u : usersOf(all)) kept.add(nm(u[0]) + " (used by " + u[1] + ")");
        String what = go.size() == 1 && !grp ? "the report " + nm(go.get(0)) : plural(go.size(), "report", "reports") + (grp ? " of " + groupTitle(g) : "");
        String text = go.isEmpty() ? "All these reports are used by other reports and are kept:\n" + String.join(", ", kept)
            : "Deletes " + what + " with " + (go.size() == 1 ? "its monitor" : "their monitors") + " and stopping criteria; the curves are taken out of the plots"
            + (grp ? ", and the plots of the group left without curves are deleted" : "") + "."
            + (kept.isEmpty() ? "" : "\nKept, used by other reports: " + String.join(", ", kept) + ".") + "\nThis cannot be undone.";
        if (confirmDelete(grp ? "Delete reports of " + groupTitle(g) : "Delete " + row, text, !go.isEmpty())) p.exec.accept(() -> removeSet(g, row));
      }), BorderLayout.CENTER);
      p.focus = TableFinder.table(p.panel);
      p.panel.revalidate();
      p.panel.repaint();
    };
    p.label = () -> {
      int a = 0, u = 0;
      for (StdReport x : data[0].std) {
        if (!x.on || x.why != null) continue;
        if (!x.def[2].equalsIgnoreCase("expression") && !x.def[4].equals("REGIONS") && x.target.isEmpty()) continue;
        if (x.existing != null) u++;
        else a++;
      }
      if (a + u == 0) return null;
      return a > 0 && u > 0 ? "Create " + a + ", update " + u : a > 0 ? "Create " + plural(a, "report", "reports") : "Update " + plural(u, "report", "reports");
    };
    p.job = () -> {
      final List<StdReport> rows = new ArrayList<>(data[0].std);
      return p.label.get() == null ? null : () -> reportsAct.run("std", rows, "");
    };
    p.reload = build;
    build.run();
    return p;
  }

  /** Finds the first JTable inside a container, for the focus on open. */
  static final class TableFinder {
    static JTable table(java.awt.Container c) {
      for (java.awt.Component k : c.getComponents()) {
        if (k instanceof JTable) return (JTable) k;
        if (k instanceof java.awt.Container) {
          JTable t = table((java.awt.Container) k);
          if (t != null) return t;
        }
      }
      return null;
    }
  }

  /** The By object page of the Reports window: quantities, statistics, objects and the reports to create. */
  Page objPage(final ReportsData[] data, final ObjNames names, final List<ObjQty> qs, final List<ObjQty> others,
      final List<ObjTarget> objs, final Runnable changed) {
    final Page p = new Page();
    final String[] plotMode = {"quantity"};   // quantity, object or none
    final List<String> stats = new ArrayList<>();
    final List<ObjRow> rows = new ArrayList<>();
    final Map<String, Boolean> picks = new HashMap<>();
    final boolean[] together = {false};
    final JTextField label = Ui.hintField("", "e.g. walls", 12);
    final JLabel summary = Ui.muted(" "), objCount = Ui.muted(" ");
    final Runnable[] refresh = {null};
    final java.awt.Color headBg = new java.awt.Color(0xF2, 0xF4, 0xF7);

    // 1 quantities
    final JPanel qChips = Ui.flow(400);
    final Map<ObjQty, javax.swing.JToggleButton> qBtn = new IdentityHashMap<>();
    final java.util.function.Consumer<ObjQty> addQ = q -> {
      final javax.swing.JToggleButton b = Ui.chip(q.label);
      b.setSelected(q.pick);
      b.setToolTipText("Field function " + q.ffName + ". Code in the report name: " + q.code + ".");
      b.addActionListener(e -> { q.pick = b.isSelected(); refresh[0].run(); });
      qBtn.put(q, b);
      qChips.add(b);
    };
    for (ObjQty q : qs) addQ.accept(q);
    // one extra chip for a scalar field picked from the list; a new pick replaces it
    final javax.swing.JToggleButton extraChip = Ui.chip(" ");
    extraChip.setVisible(false);
    qChips.add(extraChip);
    final ObjQty[] extra = {null};
    extraChip.addActionListener(e -> { if (extra[0] != null) { extra[0].pick = extraChip.isSelected(); refresh[0].run(); } });
    List<String> on = new ArrayList<>();
    on.add("More fields…");
    for (ObjQty q : others) on.add(q.label);
    final JComboBox<String> other = new JComboBox<>(on.toArray(new String[0]));
    other.setToolTipText("Another scalar field: it becomes one more chip (a new choice replaces it). Its function name is used in the report name.");
    other.addActionListener(e -> {
      int i = other.getSelectedIndex();
      if (i <= 0) return;
      ObjQty q = others.get(i - 1);
      if (extra[0] != null && extra[0] != q) { qs.remove(extra[0]); extra[0].pick = false; }
      if (!qs.contains(q)) qs.add(q);
      extra[0] = q;
      q.pick = true;
      extraChip.setText(q.label);
      extraChip.setToolTipText("Field function " + q.ffName + ". Code in the report name: " + q.code + ".");
      extraChip.setSelected(true);
      extraChip.setVisible(true);
      qChips.revalidate();
      qChips.repaint();
      other.setSelectedIndex(0);
      refresh[0].run();
    });
    final JPanel otherRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0));
    otherRow.add(other);

    // 2 statistics
    final JPanel sChips = Ui.flow(400);
    final Map<String, javax.swing.JToggleButton> sBtn = new HashMap<>();
    for (final String s : OBJ_STATS) {
      final javax.swing.JToggleButton b = Ui.chip(Ui.cap(s));
      b.setToolTipText((s.equals("volume average") ? "Regions only." : s.equals("maximum") || s.equals("minimum") ? "Boundaries and regions." : "Boundaries only.")
          + " Code in the report name: " + names.stat(s) + ".");
      b.addActionListener(e -> {
        if (b.isSelected()) { stats.add(s); stats.sort(java.util.Comparator.comparingInt(x -> Arrays.asList(OBJ_STATS).indexOf(x))); }
        else stats.remove(s);
        refresh[0].run();
      });
      sBtn.put(s, b);
      sChips.add(b);
    }

    // 3 objects, grouped by type prefix (and by region when the boundaries are in several regions)
    final java.util.function.Function<ObjTarget, String> kindOf = x -> x.region() ? "Regions" : x.kind.isEmpty() ? "Other surfaces"
        : x.kind.equals("derived") ? "Derived parts" : x.kind.equals("interface") ? "Interfaces" : x.kind;
    Set<String> bRegions = new HashSet<>();
    for (ObjTarget x : objs) if (!x.region()) bRegions.add(x.region);
    final boolean byRegion = bRegions.size() > 1;
    Set<String> contNames = new HashSet<>();
    for (ObjTarget x : objs) if (x.region() && x.cont != null) contNames.add(x.cont.name);
    final boolean byCont = contNames.size() > 1;
    final java.util.function.Function<ObjTarget, String> groupOf = x -> x.kind.equals("derived") ? "Derived parts/" + x.sub
        : x.region() && byCont && x.cont != null ? "Regions/" + x.cont.name
        : x.region() || !byRegion ? kindOf.apply(x) : kindOf.apply(x) + "  ·  " + x.region;
    // a key "A/B" is the sub-group B of A; the heading A holds all its sub-groups
    final java.util.function.ToIntFunction<ObjTarget> rank = x -> x.region() ? 3 : x.kind.equals("derived") ? 4 : x.kind.equals("interface") ? 2
        : x.kind.isEmpty() ? 1 : 0;
    final List<ObjTarget> ordered = new ArrayList<>(objs);
    ordered.sort(java.util.Comparator.comparingInt(rank).thenComparing(kindOf::apply).thenComparing(x -> x.sub)
        .thenComparing(x -> x.region() && x.cont != null ? x.cont.name : "").thenComparing(x -> x.region));
    final Map<String, List<ObjTarget>> oGroups = new LinkedHashMap<>();
    for (ObjTarget x : ordered) oGroups.computeIfAbsent(groupOf.apply(x), k -> new ArrayList<>()).add(x);
    final Set<String> oFolded = new HashSet<>();
    for (Map.Entry<String, List<ObjTarget>> g : oGroups.entrySet()) if (g.getValue().size() > 15) oFolded.add(g.getKey());
    final List<Object> oView = new ArrayList<>();   // String for a group heading, else ObjTarget
    final java.util.function.Function<String, List<ObjTarget>> oMembers = key -> {
      if (oGroups.containsKey(key)) return oGroups.get(key);
      List<ObjTarget> out = new ArrayList<>();
      for (Map.Entry<String, List<ObjTarget>> g : oGroups.entrySet()) if (g.getKey().startsWith(key + "/")) out.addAll(g.getValue());
      return out;
    };
    final JTextField search = Ui.hintField("", "Search objects", 16);
    final javax.swing.table.AbstractTableModel om = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return oView.size(); }
      @Override public int getColumnCount() { return 3; }
      @Override public String getColumnName(int c) { return new String[] {"", "Object", "Region"}[c]; }
      @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int c) { return c == 0; }
      @Override public Object getValueAt(int r, int c) {
        Object o = oView.get(r);
        if (o instanceof String) {
          List<ObjTarget> g = oMembers.apply((String) o);
          int k = 0;
          for (ObjTarget x : g) if (x.pick) k++;
          if (c == 0) return k == g.size();
          if (c == 2) return "";
          String key = (String) o;
          return Ui.groupText(key.substring(key.lastIndexOf('/') + 1), key.contains("/"), k + " of " + g.size() + " selected", oFolded.contains(o));
        }
        ObjTarget x = (ObjTarget) o;
        return c == 0 ? x.pick : c == 1 ? x.name : x.region() ? "Region" : x.region;
      }
      @Override public void setValueAt(Object v, int r, int c) {
        Object o = oView.get(r);
        boolean pick = Boolean.TRUE.equals(v);
        if (o instanceof String) for (ObjTarget x : oMembers.apply((String) o)) x.pick = pick;
        else ((ObjTarget) o).pick = pick;
        fireTableRowsUpdated(0, oView.size() - 1);
        refresh[0].run();
      }
    };
    final JTable ot = plainTable(om);
    ot.putClientProperty("simkit.empty", "No object matches.");
    ot.getColumnModel().getColumn(0).setMaxWidth(28);
    ot.getColumnModel().getColumn(0).setMinWidth(28);
    ot.getColumnModel().getColumn(1).setPreferredWidth(300);
    ot.getColumnModel().getColumn(2).setPreferredWidth(120);
    final javax.swing.table.TableCellRenderer oText = textCell((r, c) -> oView.get(r) instanceof String || c == 1 && ((ObjTarget) oView.get(r)).pick
        ? java.awt.Color.BLACK : Ui.MUTED);
    ot.setDefaultRenderer(String.class, (tb, v, sel, foc, r, c) -> {
      java.awt.Component k = oText.getTableCellRendererComponent(tb, v, sel, foc, r, c);
      Object o = oView.get(r);
      boolean head = o instanceof String, sub = head && ((String) o).contains("/");
      if (head && !tb.isRowSelected(r)) k.setBackground(sub ? Ui.SUB_BG : Ui.GROUP_BG);
      int indent = head ? (sub ? 16 : 4) : ((ObjTarget) o).kind.equals("derived") ? 30 : 18;
      if (k instanceof JLabel) ((JLabel) k).setBorder(head ? Ui.groupBorder(sub, r, indent) : BorderFactory.createEmptyBorder(0, indent, 0, 6));
      return k;
    });
    final javax.swing.table.TableCellRenderer oboxes = ot.getDefaultRenderer(Boolean.class);
    ot.setDefaultRenderer(Boolean.class, (tb, v, sel, foc, r, c) -> {
      java.awt.Component k = oboxes.getTableCellRendererComponent(tb, v, false, false, r, c);
      Object o = oView.get(r);
      k.setBackground(tb.isRowSelected(r) ? Ui.SEL : o instanceof String ? (((String) o).contains("/") ? Ui.SUB_BG : Ui.GROUP_BG) : java.awt.Color.WHITE);
      if (k instanceof javax.swing.AbstractButton) {
        ((javax.swing.AbstractButton) k).setBorderPainted(o instanceof String);
        ((javax.swing.AbstractButton) k).setBorder(o instanceof String ? Ui.groupBorder(((String) o).contains("/"), r, 0) : null);
      }
      return k;
    });
    spaceToggles(ot);
    final Runnable filter = () -> {
      String q = search.getText().trim().toLowerCase(Locale.ROOT);
      oView.clear();
      Set<String> parents = new HashSet<>();
      for (Map.Entry<String, List<ObjTarget>> g : oGroups.entrySet()) {
        List<ObjTarget> hit = new ArrayList<>();
        for (ObjTarget x : g.getValue()) if (q.isEmpty() || x.name.toLowerCase(Locale.ROOT).contains(q) || x.region.toLowerCase(Locale.ROOT).contains(q)) hit.add(x);
        if (hit.isEmpty()) continue;
        int slash = g.getKey().indexOf('/');
        if (slash > 0) {   // a sub-group: its parent heading first, once; a folded parent hides its sub-groups
          String parent = g.getKey().substring(0, slash);
          if (parents.add(parent)) oView.add(parent);
          if (q.isEmpty() && oFolded.contains(parent)) continue;
        }
        oView.add(g.getKey());
        if (!q.isEmpty() || !oFolded.contains(g.getKey())) oView.addAll(hit);
      }
      om.fireTableDataChanged();
      for (int i = 0; i < oView.size(); i++) {   // headings taller than the object rows
        Object o = oView.get(i);
        ot.setRowHeight(i, o instanceof String ? (((String) o).contains("/") ? Ui.SUB_H : Ui.GROUP_H) : 24);
      }
    };
    ot.addMouseListener(new java.awt.event.MouseAdapter() {
      @Override public void mouseClicked(java.awt.event.MouseEvent e) {   // a click on a heading folds or unfolds its group
        int r = ot.rowAtPoint(e.getPoint());
        if (r < 0 || !(oView.get(r) instanceof String) || ot.columnAtPoint(e.getPoint()) == 0) return;
        String g = (String) oView.get(r);
        if (!oFolded.remove(g)) oFolded.add(g);
        filter.run();
      }
    });
    search.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { filter.run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { filter.run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { filter.run(); }
    });
    final JButton clear = Ui.link("Clear");
    clear.setToolTipText("Clear all selected objects.");
    clear.addActionListener(e -> { for (ObjTarget x : objs) x.pick = false; om.fireTableDataChanged(); refresh[0].run(); });
    final javax.swing.JRadioButton each = new javax.swing.JRadioButton("One report per object", true),
        all = new javax.swing.JRadioButton("One report for all selected objects");
    javax.swing.ButtonGroup bg = new javax.swing.ButtonGroup();
    bg.add(each);
    bg.add(all);
    label.setEnabled(false);
    each.addActionListener(e -> { together[0] = false; label.setEnabled(false); refresh[0].run(); });
    all.addActionListener(e -> { together[0] = true; label.setEnabled(true); label.requestFocusInWindow(); refresh[0].run(); });

    // plots: chips
    final JPanel plotChips = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0));
    javax.swing.ButtonGroup pg = new javax.swing.ButtonGroup();
    String[][] pModes = {{"quantity", "Per quantity and statistic", "One plot per quantity and statistic, e.g. T_max with every object."},
        {"object", "Per object", "One plot per object, e.g. WALL_liner with every quantity and statistic."},
        {"none", "None", "Monitors only, no plot."}};
    for (final String[] m : pModes) {
      final javax.swing.JToggleButton b = Ui.chip(m[1]);
      b.setToolTipText(m[2]);
      b.setSelected(m[0].equals(plotMode[0]));
      b.addActionListener(e -> { plotMode[0] = m[0]; b.setSelected(true); refresh[0].run(); });
      pg.add(b);
      plotChips.add(b);
    }

    // 4 reports to create, grouped by the plot they go to
    final Map<String, List<ObjRow>> pGroups = new LinkedHashMap<>();
    final List<Object> pView = new ArrayList<>();   // String for a plot heading, else ObjRow
    final String noPlot = "\n";   // key of the reports without a plot; a plot name cannot hold a line break
    // a plot row: the plot name, and in Status whether it is new or exists and how many curves it gets
    final java.util.function.Function<String, String> plotName = key -> key.equals(noPlot) ? "No plot (monitors only)" : key;
    final java.util.function.Function<String, String> plotStatus = key -> {
      if (key.equals(noPlot)) return "";
      int n = 0;
      for (ObjRow x : pGroups.get(key)) if (x.action.equals("create") && x.pick) n++;
      boolean exists = data[0].plotNames.contains(key) || data[0].plotNames.contains("pl_" + key);
      return (exists ? "Existing plot  \u00B7  +" : "New plot  \u00B7  ") + plural(n, "curve", "curves");
    };
    final javax.swing.Icon chartIcon = new javax.swing.Icon() {   // plot rows: small axes with a curve
      @Override public int getIconWidth() { return 14; }
      @Override public int getIconHeight() { return 12; }
      @Override public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y) {
        java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new java.awt.Color(0x6B, 0x75, 0x80));
        g.drawLine(x + 1, y, x + 1, y + 11);
        g.drawLine(x + 1, y + 11, x + 13, y + 11);
        g.setColor(Ui.BLUE);
        g.setStroke(new java.awt.BasicStroke(1.5f));
        g.drawPolyline(new int[] {x + 3, x + 6, x + 9, x + 13}, new int[] {y + 8, y + 4, y + 7, y + 2}, 4);
        g.dispose();
      }
    };
    final javax.swing.table.AbstractTableModel pm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return pView.size(); }
      @Override public int getColumnCount() { return 3; }
      @Override public String getColumnName(int c) { return new String[] {"", "Name", "Status"}[c]; }
      @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int c) {
        if (c != 0) return false;
        Object o = pView.get(r);
        if (o instanceof String) { for (ObjRow x : pGroups.get(o)) if (x.action.equals("create")) return true; return false; }
        return ((ObjRow) o).action.equals("create");
      }
      @Override public Object getValueAt(int r, int c) {
        Object o = pView.get(r);
        if (o instanceof String) {
          if (c == 1) return plotName.apply((String) o);
          if (c == 2) return plotStatus.apply((String) o);
          boolean any = false, allOn = true;
          for (ObjRow x : pGroups.get(o)) if (x.action.equals("create")) { any = true; allOn &= x.pick; }
          return any && allOn;
        }
        ObjRow x = (ObjRow) o;
        return c == 0 ? (Object) x.pick : c == 1 ? x.name : "";
      }
      @Override public void setValueAt(Object v, int r, int c) {
        Object o = pView.get(r);
        boolean pick = Boolean.TRUE.equals(v);
        for (ObjRow x : o instanceof String ? pGroups.get(o) : Collections.singletonList((ObjRow) o)) {
          if (!x.action.equals("create")) continue;
          x.pick = pick;
          picks.put(x.name, pick);
        }
        refresh[0].run();
      }
    };
    final JTable pt = plainTable(pm);
    pt.getColumnModel().getColumn(0).setMaxWidth(28);
    pt.getColumnModel().getColumn(0).setMinWidth(28);
    pt.getColumnModel().getColumn(1).setPreferredWidth(620);
    pt.getColumnModel().getColumn(2).setPreferredWidth(240);
    final javax.swing.table.TableCellRenderer pText = textCell((r, c) -> {
      Object o = pView.get(r);
      if (o instanceof String) return java.awt.Color.BLACK;
      ObjRow x = (ObjRow) o;
      return c == 1 ? (x.action.equals("create") && x.pick ? java.awt.Color.BLACK : Ui.FAINT) : Ui.MUTED;
    });
    pt.setDefaultRenderer(String.class, (tb, v, sel, foc, r, c) -> {
      java.awt.Component k = pText.getTableCellRendererComponent(tb, v, sel, foc, r, c);
      boolean head = pView.get(r) instanceof String;
      if (k instanceof JLabel) {
        JLabel l = (JLabel) k;
        l.setIcon(head && !noPlot.equals(pView.get(r)) ? chartIcon : null);
        l.setIconTextGap(8);
        if (head) l.setFont(tb.getFont().deriveFont(Font.BOLD));
        l.setBorder(head ? Ui.groupBorder(false, r, 6) : BorderFactory.createEmptyBorder(0, 30, 0, 6));
      }
      if (head && !tb.isRowSelected(r)) k.setBackground(Ui.GROUP_BG);
      return k;
    });
    final Ui.PillCell pill = new Ui.PillCell();
    pill.setFont(pt.getFont());
    pt.getColumnModel().getColumn(2).setCellRenderer((tb, v, sel, foc, r, c) -> {
      Object o = pView.get(r);
      if (o instanceof String) {   // plot row: New plot / Existing plot and its curves
        String st = plotStatus.apply((String) o);
        java.awt.Component k = pText.getTableCellRendererComponent(tb, st, false, false, r, c);
        k.setBackground(tb.isRowSelected(r) ? Ui.SEL : Ui.GROUP_BG);
        k.setForeground(st.startsWith("Existing") ? Ui.GREEN : Ui.BLUE);
        if (k instanceof JLabel) { ((JLabel) k).setBorder(Ui.groupBorder(false, r, 8)); ((JLabel) k).setIcon(null); }
        return k;
      }
      ObjRow x = (ObjRow) o;
      pill.setBackground(tb.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
      if (x.action.equals("create")) return pill.set("New", Ui.PILL_BLUE, null, null);
      return pill.set("Present", Ui.PILL_GREEN, x.note.startsWith("same report: ") ? "as " + x.note.substring(13) : null, Ui.MUTED);
    });
    final JLabel doneMark = Ui.doneCell();
    doneMark.setToolTipText("Already in the simulation.");
    final javax.swing.table.TableCellRenderer pboxes = pt.getDefaultRenderer(Boolean.class);
    pt.setDefaultRenderer(Boolean.class, (tb, v, sel, foc, r, c) -> {
      Object o = pView.get(r);
      java.awt.Color bgc = tb.isRowSelected(r) ? Ui.SEL : o instanceof String ? Ui.GROUP_BG : java.awt.Color.WHITE;
      if (o instanceof ObjRow && !((ObjRow) o).action.equals("create")) { doneMark.setBackground(bgc); return doneMark; }
      java.awt.Component k = pboxes.getTableCellRendererComponent(tb, v, false, false, r, c);
      k.setBackground(bgc);
      return k;
    });
    spaceToggles(pt);

    refresh[0] = () -> {
      rows.clear();
      int skipped = 0, present = 0, nw = 0;
      Set<String> why = new LinkedHashSet<>();
      boolean noName = together[0] && label.getText().trim().isEmpty();
      for (ObjRow r : noName ? new ArrayList<ObjRow>() : objPlan(names, qs, stats, objs, together[0], label.getText(), plotMode[0], data[0].obj)) {
        if (r.action.equals("n/a")) { skipped++; why.add(Ui.cap(r.note)); continue; }
        if (r.action.equals("create")) {
          r.pick = !Boolean.FALSE.equals(picks.get(r.name));
          if (r.pick) nw++;
        } else present++;
        rows.add(r);
      }
      pGroups.clear();
      for (ObjRow r : rows) pGroups.computeIfAbsent(plotMode[0].equals("none") || r.plotTitle == null ? noPlot : r.plotTitle, k -> new ArrayList<>()).add(r);
      pView.clear();
      for (Map.Entry<String, List<ObjRow>> g : pGroups.entrySet()) {
        pView.add(g.getKey());
        pView.addAll(g.getValue());
      }
      pm.fireTableDataChanged();
      for (int i = 0; i < pView.size(); i++) pt.setRowHeight(i, pView.get(i) instanceof String ? Ui.GROUP_H : 24);
      int no = 0, nq = 0;
      for (ObjTarget x : objs) if (x.pick) no++;
      for (ObjQty q : qs) if (q.pick) nq++;
      List<String> miss = new ArrayList<>();
      if (nq == 0) miss.add("a quantity");
      if (stats.isEmpty()) miss.add("a statistic");
      if (no == 0) miss.add("an object");
      String empty;
      if (!miss.isEmpty()) {
        String m0 = miss.size() == 1 ? miss.get(0) : String.join(", ", miss.subList(0, miss.size() - 1)) + " and " + miss.get(miss.size() - 1);
        empty = "Select " + m0 + " to list the reports.";
      } else if (noName) {
        empty = "Enter a name for the combined report.";
      } else {
        empty = "No report fits this selection: " + String.join("; ", why) + ".";
      }
      pt.putClientProperty("simkit.empty", empty);
      pt.repaint();
      objCount.setText(no == 0 ? "None selected" : no + " selected");
      ot.repaint();
      List<String> s = new ArrayList<>();
      if (!rows.isEmpty() || skipped > 0) {
        s.add(nw + " new");
        if (present > 0) s.add(present + " present");
        if (skipped > 0) s.add(skipped + " skipped");
        int np = 0;
        for (String k : pGroups.keySet()) if (!k.equals(noPlot)) np++;
        if (np > 0) s.add(plural(np, "plot", "plots"));
      }
      summary.setText(s.isEmpty() ? " " : String.join("  ·  ", s));
      summary.setToolTipText(why.isEmpty() ? null : "<html>Skipped:<br>" + Html.esc(String.join("\n", why)).replace("\n", "<br>") + "</html>");
      changed.run();
    };
    label.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
      @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { refresh[0].run(); }
      @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { refresh[0].run(); }
      @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { refresh[0].run(); }
    });

    // the sets of reports already in the simulation; a click selects one, so the missing reports show as New
    final JPanel setsRow = Ui.flow(940);
    final java.util.function.Consumer<ObjSet> applySet = st -> {
      ObjQty q = null;
      for (ObjQty x : qs) if (x.ffName.equals(st.ffName)) q = x;
      if (q == null) for (int i = 0; i < others.size(); i++) if (others.get(i).ffName.equals(st.ffName)) { other.setSelectedIndex(i + 1); q = extra[0]; }
      for (ObjQty x : qs) {
        x.pick = x == q;
        javax.swing.JToggleButton b = qBtn.get(x);
        if (b != null) b.setSelected(x.pick);
      }
      extraChip.setSelected(extra[0] != null && extra[0] == q);
      stats.clear();
      stats.add(st.stat);
      for (Map.Entry<String, javax.swing.JToggleButton> b : sBtn.entrySet()) b.getValue().setSelected(b.getKey().equals(st.stat));
      for (ObjTarget x : objs) {
        x.pick = st.kind.equals(x.region() ? "region" : x.kind);
        if (x.pick) oFolded.remove(groupOf.apply(x));
      }
      together[0] = false;
      each.setSelected(true);
      label.setEnabled(false);
      filter.run();
      refresh[0].run();
    };
    final Runnable buildSets = () -> {
      setsRow.removeAll();
      if (!data[0].sets.isEmpty()) {
        JLabel h = Ui.muted("Existing sets:");
        setsRow.add(h);
      }
      for (final ObjSet st : data[0].sets) {
        boolean miss = st.have < st.total;
        final javax.swing.JToggleButton b = Ui.chip(st.label + "  " + st.have + "/" + st.total + (miss ? "  ⚠" : ""));
        if (miss) b.setForeground(Ui.AMBER);
        b.setToolTipText(miss ? plural(st.total - st.have, "object has", "objects have") + " no report of this set. Click to select the set: the missing reports show as New."
            : "Every object of this type has a report of this set. Click to select the set.");
        b.addActionListener(e -> { b.setSelected(false); applySet.accept(st); });
        setsRow.add(b);
      }
      setsRow.setVisible(!data[0].sets.isEmpty());
      setsRow.revalidate();
      setsRow.repaint();
    };

    JPanel left = new JPanel();
    left.setLayout(new javax.swing.BoxLayout(left, javax.swing.BoxLayout.Y_AXIS));
    left.add(step("1", "Quantities"));
    left.add(javax.swing.Box.createVerticalStrut(4));
    qChips.setAlignmentX(0f);
    left.add(qChips);
    left.add(javax.swing.Box.createVerticalStrut(4));
    other.setPreferredSize(new java.awt.Dimension(220, other.getPreferredSize().height));
    otherRow.setAlignmentX(0f);
    otherRow.setMaximumSize(new java.awt.Dimension(400, otherRow.getPreferredSize().height));
    left.add(otherRow);
    left.add(javax.swing.Box.createVerticalStrut(16));
    left.add(step("2", "Statistics"));
    left.add(javax.swing.Box.createVerticalStrut(4));
    sChips.setAlignmentX(0f);
    left.add(sChips);
    left.add(javax.swing.Box.createVerticalGlue());
    JPanel right = new JPanel(new BorderLayout(0, 6));
    JPanel t3 = new JPanel(new BorderLayout());
    JPanel t3l = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    t3l.add(step("3", "Objects"));
    t3l.add(javax.swing.Box.createHorizontalStrut(10));
    t3l.add(objCount);
    t3.add(t3l, BorderLayout.WEST);
    t3.add(clear, BorderLayout.EAST);
    JPanel rhead = new JPanel(new BorderLayout(0, 4));
    rhead.add(t3, BorderLayout.NORTH);
    rhead.add(search, BorderLayout.SOUTH);
    right.add(rhead, BorderLayout.NORTH);
    right.add(plainScroll(ot, 500, 7 * ot.getRowHeight() + ot.getRowHeight() + 6), BorderLayout.CENTER);
    JPanel mode = new JPanel();
    mode.setLayout(new javax.swing.BoxLayout(mode, javax.swing.BoxLayout.Y_AXIS));
    each.setAlignmentX(0f);
    mode.add(each);
    JPanel allRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    allRow.add(all);
    allRow.add(javax.swing.Box.createHorizontalStrut(10));
    allRow.add(new JLabel("Name"));
    allRow.add(javax.swing.Box.createHorizontalStrut(6));
    allRow.add(label);
    allRow.setAlignmentX(0f);
    mode.add(allRow);
    right.add(mode, BorderLayout.SOUTH);
    JPanel topRow = new JPanel(new BorderLayout(24, 0));
    topRow.add(left, BorderLayout.WEST);
    topRow.add(right, BorderLayout.CENTER);
    JPanel top = new JPanel(new BorderLayout(0, 12));
    top.add(setsRow, BorderLayout.NORTH);
    top.add(topRow, BorderLayout.CENTER);
    JPanel bottom = new JPanel(new BorderLayout(0, 6));
    JPanel rh = new JPanel(new BorderLayout());
    JPanel rhl = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
    rhl.add(step("4", "Reports to create"));
    rhl.add(javax.swing.Box.createHorizontalStrut(12));
    rhl.add(summary);
    rh.add(rhl, BorderLayout.WEST);
    JPanel pr = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0));
    pr.add(new JLabel("Plots"));
    pr.add(plotChips);
    rh.add(pr, BorderLayout.EAST);
    JPanel rhAll = new JPanel(new BorderLayout(0, 4));
    rhAll.add(rh, BorderLayout.NORTH);
    rhAll.add(Ui.muted("Each report gets a monitor. Its curve goes in the plot above it."), BorderLayout.SOUTH);
    bottom.add(rhAll, BorderLayout.NORTH);
    bottom.add(plainScroll(pt, 940, 5 * pt.getRowHeight() + pt.getRowHeight() + 6), BorderLayout.CENTER);
    bottom.add(Ui.muted("<html>Names follow " + Html.esc(names.pattern) + " (config/report_names.csv). Reports, monitors and plots are stored in "
        + "folders \"By object\". An existing plot gets the new curves.</html>"), BorderLayout.SOUTH);
    p.panel.setLayout(new BorderLayout(0, 16));
    p.panel.add(top, BorderLayout.NORTH);
    p.panel.add(bottom, BorderLayout.CENTER);
    p.focus = ot;
    p.label = () -> {
      int k = 0;
      for (ObjRow r : rows) if (r.pick && r.action.equals("create")) k++;
      return k == 0 ? null : "Create " + plural(k, "report", "reports");
    };
    p.job = () -> {
      final List<ObjRow> todo = new ArrayList<>();
      for (ObjRow r : rows) if (r.pick && r.action.equals("create")) todo.add(r);
      final String mode0 = plotMode[0];
      return todo.isEmpty() ? null : () -> reportsAct.run("obj", todo, mode0);
    };
    p.reload = () -> { picks.clear(); buildSets.run(); refresh[0].run(); };
    filter.run();
    buildSets.run();
    refresh[0].run();
    return p;
  }

  /** Colours of a surface type tag as {background, foreground}. */
  static java.awt.Color[] tagColors(String tok) {
    if (tok == null) return new java.awt.Color[] {java.awt.Color.WHITE, java.awt.Color.GRAY};
    switch (tok) {
      case "IN": return new java.awt.Color[] {new java.awt.Color(0xDD, 0xF2, 0xDF), new java.awt.Color(0x2E, 0x6B, 0x2E)};
      case "OUT": case "OPEN": return new java.awt.Color[] {new java.awt.Color(0xFF, 0xF1, 0xD6), new java.awt.Color(0x8A, 0x5A, 0x00)};
      case "WALL": return new java.awt.Color[] {new java.awt.Color(0xEC, 0xEF, 0xF3), new java.awt.Color(0x4A, 0x55, 0x63)};
      default: return new java.awt.Color[] {new java.awt.Color(0xDC, 0xEB, 0xFF), new java.awt.Color(0x1F, 0x4E, 0x9A)};
    }
  }

  /** Field function by its function name, e.g. WallYplus, or null if the simulation does not have it.
   *  FieldFunctionManager.has() matches display names, so it is not used. */
  Object fieldFunction(String name) {
    try {
      for (FieldFunction f : sim.getFieldFunctionManager().getObjects()) {
        if (name.equals(f.getFunctionName())) return f;
      }
    } catch (Throwable t) { /* treated as missing */ }
    return null;
  }

  /** Puts the objects in a folder of their node in the tree; "A/B" is the sub-folder B of A. Objects already in a
   *  folder stay there. The log reports the outcome. */
  void toFolder(Object manager, String folder, List<?> objs) {
    try {
      final star.base.neo.ClientServerObjectGroupManager gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(manager, "getGroupsManager");
      List<star.base.neo.ClientServerObject> loose = new ArrayList<>();
      for (Object o : objs) {
        if (o instanceof star.base.neo.ClientServerObject && !gm.findGroup((star.base.neo.ClientServerObject) o).isPresent()) {
          loose.add((star.base.neo.ClientServerObject) o);
        }
      }
      if (loose.isEmpty()) return;
      star.base.neo.ClientServerObjectGroupManager at = gm;
      String how = "added";
      for (String part : folder.split("/")) {   // each level: reuse the folder of that name, a new one would get " 2"
        star.base.neo.ClientServerObjectGroup have = null;
        for (Object g0 : at.getObjects()) if (part.equals(nm(g0)) && g0 instanceof star.base.neo.ClientServerObjectGroup) have = (star.base.neo.ClientServerObjectGroup) g0;
        if (have != null) have.addObjects(loose);
        else {
          at.groupObjects(part, loose);
          how = "new";
          for (Object g0 : at.getObjects()) if (part.equals(nm(g0)) && g0 instanceof star.base.neo.ClientServerObjectGroup) have = (star.base.neo.ClientServerObjectGroup) g0;
        }
        if (have == null) break;
        at = have.getGroupsManager();
      }
      String got = folderPath(gm, loose.get(0));
      log.line("  folder \"" + folder + "\" (" + nm(manager) + "): " + (!got.isEmpty() ? loose.size() + " object(s) in " + got + " (" + how + ")"
          : "NOT made (the objects stay where they are)"));
    } catch (Throwable t) {
      log.na("folder " + folder, t);
    }
  }

  /** Folder of the Predefined reports of a group in the tree: the tab name, then the group. */
  static String stdFolder(String group) {
    return "Predefined/" + groupTitle(group).replace("/", "-");
  }

  /** Creates one monitor per report and one plot of all of them. Returns {monitors, plot or null}. A monitor plot
   *  named 'plot' or 'legacy' (the former pl_ name) gets the new monitors instead of a second plot, and a legacy
   *  name is changed to 'plot'. */
  Object[] monitorsAndPlot(List<Object> reports, String plot, String legacy) {
    List<Monitor> monitors = new ArrayList<>();
    for (Object r : reports) {
      try { monitors.add(((Report) r).createMonitor()); }
      catch (Throwable t) { log.na("monitor of " + nm(r), t); }
    }
    if (plot == null || monitors.isEmpty()) {
      log.line("  monitors for " + monitors.size() + " report(s)");
      return new Object[] {monitors, null};
    }
    MonitorPlot have = null;
    boolean planTaken = false;
    for (Object p : sim.getPlotManager().getObjects()) {
      if (!(p instanceof MonitorPlot)) { planTaken |= plot.equals(nm(p)); continue; }
      if (plot.equals(nm(p))) have = (MonitorPlot) p;
      else if (have == null && legacy != null && legacy.equals(nm(p))) have = (MonitorPlot) p;
    }
    if (have != null && have.getObjects().isEmpty()) {   // no curve left: a new plot, as an emptied plot crashes 2402
      try {
        closePlot(have);
        sim.getPlotManager().deletePlots(new java.util.Vector<StarPlot>(Collections.singletonList((StarPlot) have)));
        log.line("  empty plot " + plot + " replaced");
        have = null;
      } catch (Throwable t) { log.na("empty plot " + plot, t); }
    }
    if (have != null) {
      try {
        List<Monitor> all = new ArrayList<>(have.getObjects());
        for (Monitor m : monitors) if (!all.contains(m)) all.add(m);
        setCurves(have, all);
        if (!plot.equals(nm(have)) && !planTaken) have.setPresentationName(plot);
        log.line("  monitors added to plot " + nm(have) + " (" + monitors.size() + " report(s))");
        return new Object[] {monitors, have};
      } catch (Throwable t) { log.na("monitors added to plot " + nm(have) + ", a new plot is made", t); }
    }
    try {
      MonitorPlot p = newPlot(monitors, plot);
      if (!plot.equals(nm(p))) p.setPresentationName(plot);
      log.line("  monitors + plot " + plot + " (" + monitors.size() + " report(s))");
      return new Object[] {monitors, p};
    } catch (Throwable t) {
      log.na("plot " + plot + " (monitors were created)", t);
      return new Object[] {monitors, null};
    }
  }

  // =====================================================================================================
  // Mesh study
  // =====================================================================================================

  static final String MESH_SCALE = "p_meshScale";

  /** One mesh length setting found in an automated mesh operation. */
  static final class MeshSetting {
    String op, control = "", what, kind;   // kind is "size" or "prism"
    Object q;                              // ScalarPhysicalQuantity holding the absolute length
    String pName, def = "", note = "";
    double raw;
    Object units;
    String state = "link";                 // "link", "linked" (follows p_meshScale), "relative" or "expr" (set by another expression)
    boolean pick;                          // ticked in the window, to be linked to p_meshScale
  }

  /** Size settings as {class, label, kind}. BaseSize and PrismWallThickness are plain quantities. The others are
   *  relative-or-absolute sizes, and only their absolute values are parametrized. */
  static final String[][] MESH_SIZES = {
      {"star.meshing.BaseSize", "baseSize", "size"},
      {"star.meshing.PartsTargetSurfaceSize", "targetSize", "size"},
      {"star.meshing.PartsMinimumSurfaceSize", "minSize", "size"},
      {"star.meshing.VolumeControlSize", "volSize", "size"},
      {"star.prismmesher.PrismThickness", "prismThick", "prism"},
      {"star.prismmesher.PrismWallThickness", "prismFirst", "prism"}};

  /** Gives each absolute mesh size a parameter p_mesh_<op>[_<control>]_<setting> with its current value and the
   *  definition ${p_mesh_...} * ${p_meshScale}. p_meshScale = 1 keeps the current mesh. */
  void toolParametrizeMesh() {
    List<MeshSetting> found = new ArrayList<>();
    List<String> relative = new ArrayList<>(), already = new ArrayList<>();
    scanMesh(found, relative, already, null);
    StringBuilder info = new StringBuilder();
    if (!relative.isEmpty()) info.append("Relative to the base size (follow it automatically, nothing to do):\n  ")
        .append(String.join("\n  ", relative)).append('\n');
    if (!already.isEmpty()) info.append("Already driven by a parameter or expression (left as they are):\n  ")
        .append(String.join("\n  ", already)).append('\n');
    List<MeshSetting> todo = new ArrayList<>();
    for (MeshSetting m : found) if (m.kind.equals("size")) todo.add(m);   // prism layer thicknesses are not scaled
    if (todo.isEmpty()) {
      log.line("no absolute mesh size to parametrize.\n" + info);
      return;
    }
    int done = linkSizes(todo);
    result(done + " mesh size(s) now follow " + MESH_SCALE + "  (Details: the list)");
    log.line(done + " mesh size(s) now follow " + MESH_SCALE + ".\n" + info);
  }

  /** Collects the absolute mesh lengths of the automated mesh operations (default values, custom controls, custom
   *  prism values). Relative sizes go to 'relative', sizes set by a parameter or expression to 'already'. */
  void scanMesh(List<MeshSetting> found, List<String> relative, List<String> already, List<MeshSetting> info) {
    for (Object op : sim.get(MeshOperationManager.class).getObjects()) {
      if (!(op instanceof AutoMeshOperation)) continue;
      String opName = nm(op);
      try { scanMeshValues(Reflect.invoke(op, "getDefaultValues"), opName, "", found, relative, already, info); }
      catch (Throwable t) { log.na("default values of " + opName, t); }
      try {
        for (Object cc : ((AutoMeshOperation) op).getCustomMeshControls().getObjects()) {
          Object cv = Reflect.tryCall(cc, "getCustomValues");
          if (cv == null) continue;
          scanMeshValues(cv, opName, nm(cc), found, relative, already, info);
          Object prism = null;
          try { prism = Reflect.invoke(cv, "get", Reflect.cls("star.prismmesher.CustomPrismValuesManager")); }
          catch (Throwable t) { /* no custom prism values on this control */ }
          if (prism != null) scanMeshValues(prism, opName, nm(cc), found, relative, already, info);
        }
      } catch (Throwable t) { log.na("custom controls of " + opName, t); }
    }
  }

  /** Links each size to its parameter p_mesh_... and to p_meshScale, created if missing. Returns the number linked. */
  int linkSizes(List<MeshSetting> todo) {
    ScalarGlobalParameter scale = findParam(MESH_SCALE);
    if (scale == null) {
      scale = newParam(MESH_SCALE, null, 1.0, null);
      log.line("  created " + MESH_SCALE + " = 1 (dimensionless)");
    }
    int done = 0;
    for (MeshSetting m : todo) {
      try {
        ScalarGlobalParameter p = findParam(m.pName);
        if (p == null) p = newParam(m.pName, "length", m.raw, m.units);
        Reflect.invoke(m.q, "setDefinition", "${" + m.pName + "} * ${" + MESH_SCALE + "}");
        done++;
        log.line(String.format("  %-26s %-14s = ${%s} * ${%s}   (%s = %s %s)", Fmt.cut(m.op + (m.control.isEmpty() ? "" : "/" + m.control), 26),
            m.what, m.pName, MESH_SCALE, m.pName, Fmt.num(m.raw), nm(m.units)));
      } catch (Throwable t) {
        log.na(m.op + " " + m.what, t);
      }
    }
    meshFolders();
    return done;
  }

  /** Moves p_meshScale to Parameters > Mesh study and the p_mesh_* sizes to Mesh study > Mesh sizes.
   *  Parameters already in another folder stay there. */
  void meshFolders() {
    try {
      GlobalParameterManager gpm = sim.get(GlobalParameterManager.class);
      List<Object> all = new ArrayList<>();
      ScalarGlobalParameter scale = findParam(MESH_SCALE);
      if (scale != null) all.add(scale);
      List<Object> sizes = new ArrayList<Object>(meshParams().values());
      all.addAll(sizes);
      if (all.isEmpty()) return;
      toFolder(gpm, "Mesh study", all);
      star.base.neo.ClientServerObjectGroupManager gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(gpm, "getGroupsManager");
      Object group = null;
      for (Object g : gm.getObjects()) if ("Mesh study".equals(nm(g))) group = g;
      if (group != null && !sizes.isEmpty()) toFolder(group, "Mesh sizes", sizes);
      if (group != null) {
        List<String> top = new ArrayList<>(), sub = new ArrayList<>();
        for (Object o : (Collection<?>) Reflect.invoke(group, "getObjects")) top.add(nm(o));
        star.base.neo.ClientServerObjectGroupManager sg = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(group, "getGroupsManager");
        for (Object g : sg.getObjects()) for (Object o : (Collection<?>) Reflect.invoke(g, "getObjects")) sub.add(nm(g) + "/" + nm(o));
        log.line("  Parameters > Mesh study: " + top + "; " + sub.size() + " in subfolders " + (sub.size() > 4 ? sub.subList(0, 4) + " ..." : sub));
      }
    } catch (Throwable t) {
      log.na("parameter folder Mesh study", t);
    }
  }

  /** One level of a mesh study, saved as a run of its own. */
  static final class MeshLevel {
    String name;
    double scale;
    boolean current;   // the open run, listed as a level but not saved again

    MeshLevel(String name, double scale) {
      this(name, scale, false);
    }

    MeshLevel(String name, double scale, boolean current) {
      this.name = name;
      this.scale = scale;
      this.current = current;
    }
  }

  /** Mesh size parameters made by Parametrize mesh (p_mesh_*), by name. */
  Map<String, ScalarGlobalParameter> meshParams() {
    Map<String, ScalarGlobalParameter> m = new LinkedHashMap<>();
    for (Object o : sim.get(GlobalParameterManager.class).getObjects()) {
      if (o instanceof ScalarGlobalParameter && nm(o).startsWith("p_mesh_")) m.put(nm(o), (ScalarGlobalParameter) o);
    }
    return m;
  }

  static String shortNum(double v) {
    String t = Fmt.num(v);
    return t.contains("e") || !t.contains(".") ? t : t.replaceAll("0+$", "").replaceAll("\\.$", "");
  }

  static String meshLabel(String what) {
    switch (what) {
      case "baseSize": return "Base size";
      case "targetSize": return "Target surface size";
      case "minSize": return "Minimum surface size";
      case "volSize": return "Volume size";
      case "prismThick": return "Prism total thickness";
      case "prismFirst": return "Prism first layer";
      default: return what;
    }
  }

  /** A number with 4 significant digits, trailing zeros removed ("" for NaN). */
  static String num4(double v) {
    if (Double.isNaN(v) || Double.isInfinite(v)) return "";
    if (v == 0) return "0";
    java.math.BigDecimal b = new java.math.BigDecimal(v).round(new java.math.MathContext(4)).stripTrailingZeros();
    return Math.abs(v) >= 1e-4 && Math.abs(v) < 1e7 ? b.toPlainString() : b.toString();
  }

  /** Cell count in short form ("2.4 M", "850 k"). */
  static String cellsShort(double n) {
    return n >= 1e6 ? String.format(Locale.ROOT, "%.1f M", n / 1e6) : n >= 1e3 ? String.format(Locale.ROOT, "%.0f k", n / 1e3)
        : String.format(Locale.ROOT, "%.0f", n);
  }

  /** Mesh study tool. Shows the levels as size factors and the mesh sizes that follow the factor, then creates one
   *  run per level next to the open run, meshed and saved. */
  void toolMeshStudy() throws IOException {
    CaseInfo c = caseOrNull();
    if (!gui) {
      if (c == null) throw new Cancel("mesh levels are saved as runs of a project: start a project first");
      if (meshParams().isEmpty() || findParam(MESH_SCALE) == null) toolParametrizeMesh();
      if (meshParams().isEmpty() || findParam(MESH_SCALE) == null) throw new Cancel("no mesh size follows " + MESH_SCALE + ": nothing to vary");
      // batch test: two levels only, to keep the run short
      double s0 = findParam(MESH_SCALE).getQuantity().getValue();
      createMeshRuns(c, meshParams(), new ArrayList<>(Arrays.asList(new MeshLevel("coarse", 1.41 * s0), new MeshLevel("medium", s0, true))), true);
      return;
    }
    if (c == null) {
      boolean go = Ui.sheet("Mesh study", "Needs a project", Ui.muted("Levels are saved as runs."),
          Ui.primary("New project..."), null);
      if (!go) throw new Cancel(null);
      toolSave();
      c = caseOrNull();
      if (c == null) throw new Cancel(null);
    }
    final List<MeshSetting> found = new ArrayList<>(), info = new ArrayList<>();
    List<String> relative = new ArrayList<>(), already = new ArrayList<>();
    scanMesh(found, relative, already, info);
    final Map<String, ScalarGlobalParameter> linked = meshParams();
    if (found.isEmpty() && linked.isEmpty()) {
      throw new Cancel("no absolute mesh size in the automated mesh operations (sizes relative to the base size only, or none): nothing to vary");
    }
    double n0 = Double.NaN;
    try { String n = cellCount(); if (n != null) n0 = Fmt.parse(n); } catch (Throwable t) { /* no mesh */ }
    final double cells0 = n0 > 0 ? n0 : Double.NaN;
    ScalarGlobalParameter sp = findParam(MESH_SCALE);
    final double scale0 = sp == null ? 1 : sp.getQuantity().getValue();
    final CaseInfo cc = c;
    Object[] r = Ui.edt(() -> meshWindow(cc, found, linked, info, cells0, scale0));
    if (r == null) throw new Cancel(null);
    @SuppressWarnings("unchecked") List<MeshSetting> link = (List<MeshSetting>) r[0];
    @SuppressWarnings("unchecked") List<MeshLevel> levels = (List<MeshLevel>) r[1];
    if (!link.isEmpty()) log.line(linkSizes(link) + " mesh size(s) now follow " + MESH_SCALE);
    if (meshParams().isEmpty() || findParam(MESH_SCALE) == null) throw new Cancel("no mesh size follows " + MESH_SCALE + ": nothing to vary");
    if ((Boolean) r[3]) {
      result("mesh sizes follow " + MESH_SCALE + " (" + meshParams().size() + "); no level created");
      return;
    }
    levels.sort((a, b) -> Double.compare(b.scale, a.scale));   // coarse to fine, so the run numbers follow that order
    createMeshRuns(c, meshParams(), levels, (Boolean) r[2]);
  }

  /** Mesh study window, on the Swing thread. info holds sizes that are shown but not changed (linked, relative or set
   *  by another expression). cells0 and scale0 are the cell count and p_meshScale of the open run, cells0 is NaN
   *  without a mesh. Returns {sizes to link, levels, mesh now, sizes only} or null. */
  Object[] meshWindow(final CaseInfo c, final List<MeshSetting> found, final Map<String, ScalarGlobalParameter> linked,
      final List<MeshSetting> info, final double cells0, final double scale0) {
    // base size at factor 1, from a linked parameter or else from a found size
    double b0 = Double.NaN;
    String bu = "";
    for (Map.Entry<String, ScalarGlobalParameter> e : linked.entrySet()) {
      if (Double.isNaN(b0) && e.getKey().endsWith("baseSize")) {
        b0 = e.getValue().getQuantity().getValue();
        try { bu = nm(e.getValue().getQuantity().getUnits()); } catch (Throwable t) { /* none */ }
      }
    }
    for (MeshSetting m : found) if (Double.isNaN(b0) && m.what.equals("baseSize")) { b0 = m.raw / (scale0 > 0 ? scale0 : 1); bu = nm(m.units); }
    final double base = b0;
    final String unit = bu;
    final int next = nextRun(c.caseDir);

    // ----- levels, coarse at the top, relative to the open run (factor 1) -----
    final double cur0 = scale0 > 0 ? scale0 : 1;   // p_meshScale of the open run
    final List<LevelRow> lrows = new ArrayList<>();
    lrows.add(new LevelRow("coarse", 1.41, false));
    lrows.add(new LevelRow("medium", 1, true));
    lrows.add(new LevelRow("fine", 1 / 1.41, false));
    final JTable[] tref = {null};
    final javax.swing.table.AbstractTableModel lm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return lrows.size(); }
      @Override public int getColumnCount() { return 7; }
      @Override public String getColumnName(int col) {
        return new String[] {"", "Level", "Size factor", "Base size" + (unit.isEmpty() ? "" : " [" + unit + "]"), "Cells (est.)", "Run", MESH_SCALE}[col];
      }
      @Override public boolean isCellEditable(int r, int col) { return col == 1 || (col == 2 && !lrows.get(r).current); }
      @Override public Object getValueAt(int r, int col) {
        LevelRow x = lrows.get(r);
        switch (col) {
          case 1: return x.name;
          case 2: return num4(x.f);
          case 3: return Double.isNaN(base) || Double.isNaN(x.f) ? "" : num4(base * cur0 * x.f);
          case 4:
            if (Double.isNaN(cells0) || !(x.f > 0)) return "";
            return x.current ? cellsShort(cells0) : "~" + cellsShort(cells0 / Math.pow(x.f, 3));
          case 5:
            if (x.current) return c.caseId;
            int k = 0;
            for (LevelRow y : lrows) { if (y == x) break; if (!y.current) k++; }
            return x.name.trim().isEmpty() ? "" : runId(next + k) + "_" + x.name.trim();
          case 6: return num4(cur0 * x.f);
          default: return "";
        }
      }
      @Override public void setValueAt(Object v, int r, int col) {
        LevelRow x = lrows.get(r);
        if (col == 1) { x.name = String.valueOf(v).trim(); x.named = true; }
        else x.f = Fmt.parse(String.valueOf(v));
        resortLevels(lrows, tref[0], this);
      }
    };
    final JTable table = plainTable(lm);
    tref[0] = table;
    table.setShowHorizontalLines(false);   // keeps the rail continuous, the cells draw their own bottom line
    table.setIntercellSpacing(new java.awt.Dimension(0, 0));
    table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
    final javax.swing.border.Border line = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Ui.RULE),
        BorderFactory.createEmptyBorder(0, 8, 0, 8));
    final java.util.function.BiFunction<Integer, Boolean, java.awt.Color> rowBg = (r, sel) -> sel ? Ui.SEL : lrows.get(r).current ? Ui.BAND : java.awt.Color.WHITE;
    final java.util.function.Function<Integer, javax.swing.table.DefaultTableCellRenderer> cell = align -> {
      javax.swing.table.DefaultTableCellRenderer t = new javax.swing.table.DefaultTableCellRenderer() {
        private static final long serialVersionUID = 1L;
        @Override public java.awt.Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean f, int r, int col) {
          super.getTableCellRendererComponent(tb, v, false, false, r, col);
          LevelRow x = lrows.get(r);
          int mc = tb.convertColumnIndexToModel(col);
          setBorder(line);
          setBackground(rowBg.apply(r, tb.isRowSelected(r)));
          setForeground(mc == 1 || (mc == 2 && !x.current) ? java.awt.Color.BLACK : Ui.MUTED);
          setFont(tb.getFont().deriveFont(x.current && mc == 1 ? Font.BOLD : Font.PLAIN));
          setToolTipText(null);
          return this;
        }
      };
      t.setHorizontalAlignment(align);
      return t;
    };
    table.setDefaultRenderer(Object.class, cell.apply(javax.swing.SwingConstants.LEFT));
    javax.swing.table.TableColumnModel cm = table.getColumnModel();
    javax.swing.table.TableColumn cRail = cm.getColumn(0), cBase = cm.getColumn(3), cCells = cm.getColumn(4), cRun = cm.getColumn(5), cScale = cm.getColumn(6);
    for (int col = 2; col <= 4; col++) cm.getColumn(col).setCellRenderer(cell.apply(javax.swing.SwingConstants.RIGHT));
    cScale.setCellRenderer(cell.apply(javax.swing.SwingConstants.RIGHT));
    final Ui.PillCell runPill = new Ui.PillCell() {
      private static final long serialVersionUID = 1L;
      @Override protected void paintComponent(java.awt.Graphics g) {
        super.paintComponent(g);
        g.setColor(Ui.RULE);
        g.fillRect(0, getHeight() - 1, getWidth(), 1);
      }
    };
    runPill.setFont(table.getFont());
    cRun.setCellRenderer((tb, v, sel, foc, r, col) -> {
      LevelRow x = lrows.get(r);
      runPill.setBackground(rowBg.apply(r, tb.isRowSelected(r)));
      if (x.current) {
        boolean scaled = Math.abs(scale0 - 1) > 1e-9;
        runPill.set("Current", Ui.PILL_BLUE, c.caseId, Ui.MUTED);
        runPill.setToolTipText("The open run. Listed in mesh_study.csv with its cell count; not saved again."
            + (scaled ? " Its " + MESH_SCALE + " is " + num4(scale0) + ": the new runs get " + num4(scale0) + " × their factor." : ""));
        return runPill;
      }
      return runPill.set(null, null, String.valueOf(v), Ui.MUTED);
    });
    final MeshRail rail = new MeshRail();
    cRail.setCellRenderer((tb, v, sel, foc, r, col) -> {
      LevelRow x = lrows.get(r);
      rail.first = r == 0;
      rail.last = r == tb.getRowCount() - 1;
      rail.current = x.current;
      rail.bg = rowBg.apply(r, tb.isRowSelected(r));
      rail.setToolTipText(x.current ? "Current mesh (reference)" : x.f > 1 ? "Coarser than the current mesh" : "Finer than the current mesh");
      return rail;
    });
    cRail.setMinWidth(40);
    cRail.setMaxWidth(40);
    int[] w = {40, 120, 90, 110, 100, 180, 90};
    for (int i = 1; i < w.length; i++) cm.getColumn(i).setPreferredWidth(w[i]);
    if (Math.abs(scale0 - 1) > 1e-9) {   // open run not at factor 1: show p_meshScale of each level next to its factor
      cScale.setHeaderValue(MESH_SCALE);
      cm.moveColumn(6, 3);
      cRun.setPreferredWidth(140);
    } else {
      table.removeColumn(cScale);
    }
    table.getTableHeader().setToolTipText("Cells (est.): current cell count / (size factor)³. Unscaled prism layers and expression sizes "
        + "give a smaller change.");
    if (Double.isNaN(cells0)) table.removeColumn(cCells);
    if (Double.isNaN(base)) table.removeColumn(cBase);

    final JComboBox<String> ratio = new JComboBox<>(new String[] {"1.2", "1.3", "1.41", "1.5", "2"});
    ratio.setEditable(true);
    ratio.setSelectedItem("1.41");
    ratio.setPreferredSize(new java.awt.Dimension(80, ratio.getPreferredSize().height));
    ratio.setToolTipText("Size ratio between two neighbouring levels. 1.3 or more is recommended for GCI. 1.41 gives about 2.8 times the cells in 3-D.");
    final java.util.function.DoubleSupplier rr = () -> {
      double x = Fmt.parse(String.valueOf(ratio.getEditor().getItem()));
      return x > 1 ? x : 1.41;
    };
    final Runnable applyRatio = () -> {
      if (table.isEditing()) table.getCellEditor().stopCellEditing();
      double x = Fmt.parse(String.valueOf(ratio.getEditor().getItem()));
      if (x > 1) {
        int i0 = 0;
        for (int i = 0; i < lrows.size(); i++) if (lrows.get(i).current) i0 = i;
        for (int i = 0; i < lrows.size(); i++) lrows.get(i).f = Math.pow(x, i0 - i);
      }
      resortLevels(lrows, table, lm);   // also for an invalid ratio, so the note explains why nothing changed
    };
    ratio.addActionListener(e -> applyRatio.run());
    final JButton addC = Ui.link("+ Add coarser level"), addF = Ui.link("+ Add finer level"), del = Ui.link("Remove level");
    addC.setMnemonic('C');
    addF.setMnemonic('F');
    del.setMnemonic('R');
    final Runnable delState = () -> {
      int i = table.getSelectedRow();
      boolean cur = i >= 0 && lrows.get(i).current;
      del.setEnabled(i >= 0 && !cur);
      del.setToolTipText(cur ? "The current mesh is the reference. It cannot be removed." : null);
    };
    table.getSelectionModel().addListSelectionListener(e -> delState.run());
    delState.run();
    final java.util.function.Consumer<Boolean> addLevel = coarser -> {
      if (table.isEditing()) table.getCellEditor().stopCellEditing();
      double ext = 1;
      for (LevelRow x : lrows) if (x.f > 0) ext = coarser ? Math.max(ext, x.f) : Math.min(ext, x.f);
      LevelRow n = new LevelRow("", coarser ? ext * rr.getAsDouble() : ext / rr.getAsDouble(), false);
      lrows.add(n);
      resortLevels(lrows, table, lm);
      int i = lrows.indexOf(n);
      table.setRowSelectionInterval(i, i);
    };
    addC.addActionListener(e -> addLevel.accept(true));
    addF.addActionListener(e -> addLevel.accept(false));
    del.addActionListener(e -> {
      int i = table.getSelectedRow();
      if (i < 0 || lrows.get(i).current) return;
      if (table.isEditing()) table.getCellEditor().cancelCellEditing();
      lrows.remove(i);
      resortLevels(lrows, table, lm);
      int j = Math.min(i, lrows.size() - 1);
      if (j >= 0) table.setRowSelectionInterval(j, j);
    });
    table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("DELETE"), "simkit.del");
    table.getActionMap().put("simkit.del", new javax.swing.AbstractAction() {
      private static final long serialVersionUID = 1L;
      @Override public void actionPerformed(java.awt.event.ActionEvent e) { if (!table.isEditing()) del.doClick(); }
    });
    resortLevels(lrows, table, lm);

    // ----- mesh sizes -----
    final List<MeshSetting> rows = new ArrayList<>();
    for (MeshSetting m : info) if (m.state.equals("linked")) rows.add(m);
    for (MeshSetting m : found) { m.state = "link"; m.pick = m.kind.equals("size"); rows.add(m); }
    for (MeshSetting m : info) if (m.state.equals("relative")) rows.add(m);
    for (MeshSetting m : info) if (m.state.equals("expr")) rows.add(m);
    final javax.swing.table.AbstractTableModel sm = new javax.swing.table.AbstractTableModel() {
      private static final long serialVersionUID = 1L;
      @Override public int getRowCount() { return rows.size(); }
      @Override public int getColumnCount() { return 5; }
      @Override public String getColumnName(int col) { return new String[] {"", "Operation / control", "Setting", "Value", "Status"}[col]; }
      @Override public Class<?> getColumnClass(int col) { return col == 0 ? Boolean.class : String.class; }
      @Override public boolean isCellEditable(int r, int col) { return col == 0 && rows.get(r).state.equals("link"); }
      @Override public Object getValueAt(int r, int col) {
        MeshSetting m = rows.get(r);
        switch (col) {
          case 0: return m.pick;
          case 1: return m.op + (m.control.isEmpty() ? "" : " / " + m.control);
          case 2: return meshLabel(m.what);
          case 3: return Double.isNaN(m.raw) ? "" : num4(m.raw) + (m.units == null ? "" : " " + nm(m.units));
          default: return "";
        }
      }
      @Override public void setValueAt(Object v, int r, int col) {
        rows.get(r).pick = Boolean.TRUE.equals(v);
        fireTableRowsUpdated(r, r);
      }
    };
    final JTable st = plainTable(sm);
    st.putClientProperty("simkit.empty", "No absolute mesh size.");
    st.setDefaultRenderer(String.class, textCell((r, col) -> rows.get(r).state.equals("link") && !rows.get(r).pick ? Ui.MUTED
        : col == 3 ? Ui.MUTED : java.awt.Color.BLACK));
    final Ui.PillCell pill = new Ui.PillCell();
    pill.setFont(st.getFont());
    st.getColumnModel().getColumn(4).setCellRenderer((tb, v, sel, foc, r, col) -> {
      MeshSetting m = rows.get(r);
      pill.setBackground(tb.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE);
      switch (m.state) {
        case "linked": return pill.set("Linked", Ui.PILL_GREEN, null, null);
        case "relative": return pill.set(null, null, "Relative to base size", Ui.MUTED);
        case "expr":
          pill.set("Expression", Ui.PILL_AMBER, "not scaled", Ui.MUTED);
          pill.setToolTipText(m.def);
          return pill;
        default: return m.pick ? pill.set("Link", Ui.PILL_BLUE, null, null) : pill.set(null, null, "Not scaled", Ui.MUTED);
      }
    });
    final JLabel doneMark = Ui.doneCell(), blank = new JLabel();
    doneMark.setToolTipText("Already follows " + MESH_SCALE + ".");
    blank.setOpaque(true);
    final javax.swing.table.TableCellRenderer boxes = st.getDefaultRenderer(Boolean.class);
    st.setDefaultRenderer(Boolean.class, (tb, v, sel, foc, r, col) -> {
      java.awt.Color bg = tb.isRowSelected(r) ? Ui.SEL : java.awt.Color.WHITE;
      MeshSetting m = rows.get(r);
      if (m.state.equals("linked")) { doneMark.setBackground(bg); return doneMark; }
      if (!m.state.equals("link")) { blank.setBackground(bg); return blank; }
      java.awt.Component k = boxes.getTableCellRendererComponent(tb, v, false, false, r, col);
      k.setBackground(bg);
      return k;
    });
    st.getColumnModel().getColumn(0).setMaxWidth(28);
    st.getColumnModel().getColumn(0).setMinWidth(28);
    int[] sw = {28, 200, 150, 100, 170};
    for (int i = 1; i < sw.length; i++) st.getColumnModel().getColumn(i).setPreferredWidth(sw[i]);
    spaceToggles(st);
    boolean anyPrism = false;
    for (MeshSetting m : found) anyPrism |= m.kind.equals("prism");
    int nExpr = 0;
    for (MeshSetting m : rows) if (m.state.equals("expr")) nExpr++;
    final int exprCount = nExpr;

    // ----- note and button -----
    final JLabel note = new JLabel(" ");
    note.setForeground(Ui.AMBER);
    final JButton ok = Ui.primary("Create 2 runs");
    final boolean[] only = {false};
    final Runnable upd = () -> {
      int nNew = 0;
      for (LevelRow x : lrows) if (!x.current) nNew++;
      ok.setText("Create " + plural(nNew, "run", "runs"));
      ok.setEnabled(nNew > 0);
      String t = " ";
      List<Double> sorted = new ArrayList<>();
      for (LevelRow x : lrows) if (x.f > 0) sorted.add(x.f);
      sorted.sort(java.util.Collections.reverseOrder());
      String low = null;
      for (int i = 0; i + 1 < sorted.size() && low == null; i++) {
        double q = sorted.get(i) / sorted.get(i + 1);
        if (q < 1.3 && q > 1 + 1e-9) low = "Ratio " + num4(q) + " between factors " + num4(sorted.get(i)) + " and " + num4(sorted.get(i + 1))
            + ": below 1.3, GCI is sensitive to solver noise.";
      }
      int n = lrows.size();
      double rx = Fmt.parse(String.valueOf(ratio.getEditor().getItem()));
      if (!(rx > 1)) t = "Refinement ratio: enter a number above 1 (1.41 is usual).";
      else if (exprCount > 0) t = exprCount + (exprCount == 1 ? " size set by an expression will not scale" : " sizes set by an expression will not scale")
          + ": the refinement is not uniform.";
      else if (low != null) t = low;
      else if (n < 3) t = n + (n == 1 ? " level" : " levels") + ": GCI needs 3.";
      else if (Double.isNaN(cells0)) t = c.caseId + " has no mesh: its cell count is left empty in mesh_study.csv.";
      note.setText(t);
    };
    lm.addTableModelListener(e -> upd.run());
    upd.run();
    final javax.swing.JCheckBox meshNow = new javax.swing.JCheckBox("Mesh each new run now", true);
    meshNow.setFont(meshNow.getFont().deriveFont(Font.PLAIN));
    JButton onlyLink = Ui.link("Parametrize sizes only");
    onlyLink.setToolTipText("Links the ticked sizes to " + MESH_SCALE + " (1 = current sizes) and closes. No run is created.");
    onlyLink.addActionListener(e -> {
      only[0] = true;
      ok.doClick();
    });

    // ----- layout -----
    JPanel body = new JPanel();
    body.setLayout(new javax.swing.BoxLayout(body, javax.swing.BoxLayout.Y_AXIS));
    java.util.function.Function<String, JLabel> head = s -> {
      JLabel l = new JLabel(s);
      l.setFont(l.getFont().deriveFont(Font.BOLD));
      return l;
    };
    JPanel ratioRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
    ratioRow.add(new JLabel("Refinement ratio"));
    ratioRow.add(ratio);
    JPanel links = new JPanel(new BorderLayout());
    JPanel ll = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
    ll.add(addC);
    ll.add(addF);
    ll.add(del);
    links.add(ll, BorderLayout.WEST);
    JPanel meshPane = new JPanel();
    meshPane.setLayout(new javax.swing.BoxLayout(meshPane, javax.swing.BoxLayout.Y_AXIS));
    meshPane.add(meshNow);
    JLabel mn1 = Ui.muted("Gives the cell count of each new run. STAR-CCM+ is busy until the last mesh is done.");
    mn1.setBorder(BorderFactory.createEmptyBorder(0, 24, 0, 0));
    meshPane.add(mn1);
    meshPane.add(javax.swing.Box.createVerticalStrut(6));
    meshPane.add(Ui.muted("The solution is cleared in each new run. " + c.caseId + " is unchanged on disk."));
    for (java.awt.Component k : meshPane.getComponents()) ((javax.swing.JComponent) k).setAlignmentX(0f);
    JLabel sizesHead = head.apply("Mesh sizes");
    List<javax.swing.JComponent> parts = new ArrayList<>();
    parts.add(head.apply("Levels"));
    parts.add(Ui.muted("<html>" + c.caseId + " is the reference (factor 1). Each other level is a copy of it with the linked sizes × its factor:"
        + "<br>above 1 coarser, below 1 finer.</html>"));
    parts.add(ratioRow);
    parts.add(plainScroll(table, 640, table.getRowHeight() * 5 + 6));
    parts.add(links);
    parts.add(note);
    parts.add(sizesHead);
    parts.add(plainScroll(st, 640, table.getRowHeight() * (Math.max(2, Math.min(rows.size(), 7)) + 1) + 6));
    if (anyPrism) parts.add(Ui.muted("Prism rows not ticked: same near-wall mesh and y+ on every level."));
    parts.add(meshPane);
    for (javax.swing.JComponent k : parts) {
      k.setAlignmentX(0f);
      if (k == sizesHead || k == meshPane) body.add(javax.swing.Box.createVerticalStrut(14));
      body.add(k);
      body.add(javax.swing.Box.createVerticalStrut(6));
    }
    final List<MeshLevel> out = new ArrayList<>();
    String sub = "From " + c.caseId + (c.label.isEmpty() ? "" : " " + c.label) + "  ·  runs saved in mesh_study_" + c.caseId + "/";
    boolean go = Ui.sheet("Mesh study", sub, body, ok, () -> {
      if (table.isEditing()) table.getCellEditor().stopCellEditing();
      boolean any = !linked.isEmpty();
      for (MeshSetting m : found) any |= m.pick;
      if (!any) { only[0] = false; return "Tick at least one mesh size."; }
      if (only[0]) return null;
      out.clear();
      Set<String> seen = new HashSet<>();
      int nNew = 0;
      for (int i = 0; i < lrows.size(); i++) {
        LevelRow x = lrows.get(i);
        String n = x.name.trim();
        if (n.isEmpty()) return "Row " + (i + 1) + ": give the level a name (it goes in the file name).";
        try { n = runName(n); } catch (Cancel e) { return "Level '" + n + "': letters, digits, _ and - only."; }
        if (!seen.add(n)) return "Two levels are called '" + n + "'.";
        if (!(x.f > 0)) return "Level '" + n + "': the size factor must be a number above 0.";
        if (!x.current && Math.abs(x.f - 1) < 1e-3) return "Level '" + n + "': size factor 1 is the current mesh. Change the factor or remove the level.";
        for (MeshLevel L : out) if (Math.abs(L.scale / (cur0 * x.f) - 1) < 1e-3) return "Levels '" + L.name + "' and '" + n + "' have the same size factor.";
        out.add(new MeshLevel(n, cur0 * x.f, x.current));
        if (!x.current) nNew++;
      }
      return nNew == 0 ? "Add at least one level." : null;
    }, onlyLink);
    if (!go) return null;
    List<MeshSetting> link = new ArrayList<>();
    for (MeshSetting m : found) if (m.pick) link.add(m);
    return new Object[] {link, out, meshNow.isSelected(), only[0]};
  }

  /** A row of the levels table: name (typed or by position), factor relative to the open run, open run or not. */
  static final class LevelRow {
    String name;
    boolean named, current;
    double f;

    LevelRow(String name, double f, boolean current) {
      this.name = name;
      this.f = f;
      this.current = current;
    }
  }

  /** Sorts the ladder coarse to fine, names the rows not named by the user by position, keeps the selected row. */
  static void resortLevels(List<LevelRow> rows, JTable table, javax.swing.table.AbstractTableModel m) {
    int si = table == null ? -1 : table.getSelectedRow();
    LevelRow sel = si >= 0 && si < rows.size() ? rows.get(si) : null;
    rows.sort((a, b) -> Double.isNaN(a.f) ? 1 : Double.isNaN(b.f) ? -1 : Double.compare(b.f, a.f));
    int n = rows.size();
    String[] auto = n == 1 ? new String[] {"medium"} : n == 2 ? new String[] {"coarse", "fine"} : n == 3 ? new String[] {"coarse", "medium", "fine"}
        : n == 4 ? new String[] {"coarse", "medium", "fine", "finer"} : n == 5 ? new String[] {"coarser", "coarse", "medium", "fine", "finer"} : null;
    for (int i = 0; i < n; i++) if (!rows.get(i).named) rows.get(i).name = auto != null ? auto[i] : "level" + (i + 1);
    m.fireTableDataChanged();
    if (sel != null && table != null) {
      int i = rows.indexOf(sel);
      if (i >= 0) table.setRowSelectionInterval(i, i);
    }
  }

  /** The rail cell of the levels ladder: a vertical line through all rows, a solid node for the open run, hollow nodes
   *  for the levels made from it. Sizes follow the row height (HiDPI). */
  static final class MeshRail extends javax.swing.JComponent {
    private static final long serialVersionUID = 1L;
    boolean first, last, current;
    java.awt.Color bg = java.awt.Color.WHITE;

    @Override protected void paintComponent(java.awt.Graphics g) {
      java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
      g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
      int w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2;
      g2.setColor(bg);
      g2.fillRect(0, 0, w, h);
      if (!(first && last)) {
        g2.setColor(Ui.FAINT);
        g2.setStroke(new java.awt.BasicStroke(Math.max(2f, h / 12f)));
        g2.drawLine(cx, first ? cy : 0, cx, last ? cy : h);
      }
      int r = Math.round(h * (current ? 0.29f : 0.21f));
      if (current) {
        g2.setColor(Ui.BLUE);
        g2.fillOval(cx - r, cy - r, 2 * r, 2 * r);
      } else {
        g2.setColor(java.awt.Color.WHITE);
        g2.fillOval(cx - r, cy - r, 2 * r, 2 * r);
        g2.setColor(Ui.BLUE);
        g2.setStroke(new java.awt.BasicStroke(1.5f));
        g2.drawOval(cx - r, cy - r, 2 * r, 2 * r);
      }
      g2.dispose();
    }
  }

  /** Saves one run per level (R008_coarse, R009_medium ...), based on the open run, with mesh_study, mesh_level,
   *  mesh_scale and mesh_cells in its record. Writes mesh_study.csv with the fine level first, the order the GCI
   *  calculator expects. The open file stays unchanged on disk. */
  void createMeshRuns(CaseInfo c, Map<String, ScalarGlobalParameter> params, List<MeshLevel> levels, boolean mesh) throws IOException {
    ScalarGlobalParameter scale = findParam(MESH_SCALE);
    double scale0 = scale.getQuantity().getValue();
    double base = Double.NaN;
    for (Map.Entry<String, ScalarGlobalParameter> e : params.entrySet()) {
      if (Double.isNaN(base) && e.getKey().endsWith("baseSize")) base = e.getValue().getQuantity().getValue();
    }
    String study = c.caseId + " " + Fmt.iso();
    star.meshing.MeshPipelineController pipe = sim.get(star.meshing.MeshPipelineController.class);
    List<String> made = new ArrayList<>();
    List<String[]> table = new ArrayList<>();
    CaseInfo last = null;
    String cellsNow = "";   // cell count of the open run before any change
    try { String n = cellCount(); if (n != null && Fmt.parse(n) > 0) cellsNow = shortNum(Fmt.parse(n)); } catch (Throwable t) { /* no mesh */ }
    int nNew = 0;
    for (MeshLevel L : levels) if (!L.current) nNew++;
    log.line("mesh study from " + c.caseId + ": " + levels.size() + " level(s), " + nNew + " new run(s)" + (mesh ? ", meshed now" : ", saved without a mesh"));
    for (MeshLevel L : levels) {
      if (L.current) {   // the open run: listed and marked in its record, not saved again
        made.add(c.caseId + " " + L.name + (cellsNow.isEmpty() ? "" : " " + cellsNow + " cells") + " (current)");
        table.add(0, new String[] {L.name, c.caseId, num4(scale0), Double.isNaN(base) ? "" : num4(base * scale0), cellsNow, ""});
        try {
          Path rec = runRecord(c.caseDir, c.nnn);
          Map<String, String> id = readIdentity(rec);
          id.put("mesh_study", study);
          id.put("mesh_level", L.name);
          id.put("mesh_scale", shortNum(scale0));
          if (!cellsNow.isEmpty()) id.put("mesh_cells", cellsNow);
          Fs.write(rec, identityText(id));
        } catch (Throwable t) { log.na("mesh level in the record of " + c.caseId, t); }
        continue;
      }
      scale.getQuantity().setValue(L.scale);
      try { sim.getSolution().clearSolution(); } catch (Throwable t) { log.na("clear the solution", t); }
      String cells = "";
      if (mesh) {
        log.line("  " + L.name + ": meshing with " + MESH_SCALE + " = " + shortNum(L.scale) + " ...");
        pipe.generateVolumeMesh();
        String n = cellCount();
        cells = n == null ? "" : shortNum(Fmt.parse(n));
      } else {
        try { pipe.clearGeneratedMeshes(); } catch (Throwable t) { log.na("clear the mesh", t); }
      }
      Map<String, String> extra = new LinkedHashMap<>();
      extra.put("mesh_study", study);
      extra.put("mesh_level", L.name);
      extra.put("mesh_scale", shortNum(L.scale));
      if (!cells.isEmpty()) extra.put("mesh_cells", cells);
      CaseInfo n = saveRun(c.caseDir, L.name, "mesh study: " + L.name + " (size factor " + shortNum(L.scale) + ")", c, extra,
          "mesh_study_" + c.caseId);
      made.add((n == null ? "?" : n.caseId) + " " + L.name + (cells.isEmpty() ? "" : " " + cells + " cells"));
      table.add(0, new String[] {L.name, n == null ? "" : n.caseId, num4(L.scale), Double.isNaN(base) ? "" : num4(base * L.scale), cells, ""});
      last = n;
    }
    String csvNote = "";
    try {
      Path csv = c.caseDir.resolve("mesh_study_" + c.caseId).resolve("mesh_study.csv");
      String[] headRow = {"level", "run", "size_factor", "base_size", "cells", "phi"};
      List<String[]> all = new ArrayList<>();
      if (Files.isRegularFile(csv)) {   // a later study from the same run appends its rows
        List<String[]> old = Csv.parse(Fs.read(csv));
        for (int i = 1; i < old.size(); i++) all.add(old.get(i));
      }
      all.addAll(table);
      Csv.write(csv, headRow, all);
      csvNote = "; table: mesh_study_" + c.caseId + "/mesh_study.csv";
      log.line("  table of the levels: " + csv);
    } catch (Throwable t) { log.na("mesh_study.csv", t); }
    log.line("mesh levels saved as runs; " + c.simFile.getFileName() + " is unchanged on disk (" + MESH_SCALE + " = " + shortNum(scale0)
        + ").");
    result(made.size() + " mesh level(s) (" + nNew + " run(s) created): " + String.join(", ", made)
        + (last == null ? "" : ". Now in " + last.simFile.getFileName()) + csvNote);
  }

  /** Looks for the known size objects in a values manager (default, custom or custom prism values). If info is not
   *  null, it also receives the sizes that are relative, linked to p_meshScale or set by another expression. */
  void scanMeshValues(Object values, String op, String control, List<MeshSetting> found, List<String> relative,
      List<String> already, List<MeshSetting> info) {
    for (String[] s : MESH_SIZES) {
      Class<?> k = Reflect.cls(s[0]);
      if (k == null) continue;
      Object v;
      try { v = Reflect.invoke(values, "get", k); } catch (Throwable t) { continue; }   // not present or not activated
      if (v == null) continue;
      String where = op + (control.isEmpty() ? "" : "/" + control) + " " + s[1];
      MeshSetting m = new MeshSetting();
      m.op = op;
      m.control = control;
      m.what = s[1];
      m.kind = s[2];
      Object q = v;
      if (Reflect.has(v, "getRelativeOrAbsoluteOption")) {
        Object opt = Reflect.tryCall(Reflect.tryCall(v, "getRelativeOrAbsoluteOption"), "getSelectedElement");
        if (opt == null || !String.valueOf(opt).toUpperCase(Locale.ROOT).contains("ABSOLUTE")) {
          relative.add(where);
          if (info != null) { m.state = "relative"; m.raw = Double.NaN; info.add(m); }
          continue;
        }
        q = Reflect.tryCall(v, "getAbsoluteSizeValue");
      }
      if (q == null || !Reflect.has(q, "setDefinition", String.class)) continue;
      Object raw = Reflect.tryCall(q, "getRawValue");
      m.raw = raw instanceof Number ? ((Number) raw).doubleValue() : Double.NaN;
      m.units = Reflect.tryCall(q, "getUnits");
      Object def = Reflect.tryCall(q, "getDefinition");
      if (def != null && String.valueOf(def).contains("$")) {
        m.def = String.valueOf(def);
        boolean own = m.def.contains("${" + MESH_SCALE + "}");
        if (!own) already.add(where + " = " + def);   // links to p_meshScale are not listed as other expressions
        if (info != null) { m.state = own ? "linked" : "expr"; info.add(m); }
        continue;
      }
      m.q = q;
      m.pName = "p_mesh_" + Fs.fileSafe(op).replaceAll("[^A-Za-z0-9]", "")
          + (control.isEmpty() ? "" : "_" + Fs.fileSafe(control).replaceAll("[^A-Za-z0-9]", "")) + "_" + s[1];
      if (Double.isNaN(m.raw)) continue;
      found.add(m);
    }
  }

  // =====================================================================================================
  // Heat map
  // =====================================================================================================

  static final String HEAT_PAGE = "lib/heatmap/heat_map.html", HEAT_DATA = "<script type=\"application/json\" id=\"data\">";

  /** Heat map: reads the heat flows of the chosen regions and writes them in a web page next to the simulation file. */
  void toolHeatMap() {
    CaseInfo c = requireCase();
    List<Region> all = new ArrayList<>(sim.getRegionManager().getRegions());
    if (all.isEmpty()) throw new Cancel("the simulation has no region");
    if (fieldFunction("Temperature") == null) throw new Cancel("no energy model: there is no heat flow to read");
    HeatMap h = new HeatMap();
    if (gui && !heatDialog(all, h)) throw new Cancel("");
    if (!gui) h.regions.addAll(all);
    Path out;
    try {
      h.read();
      if (h.flows.isEmpty()) throw new Cancel("no heat flow to read: mesh the model and run it first");
      out = h.write(c);
    } catch (IOException e) {
      throw new RuntimeException("heat map not written: " + e.getMessage(), e);
    } finally {
      h.clean();
    }
    for (String n : h.notes) log.line("  note: " + n);
    log.line("wrote " + out);
    result("heat map " + out.getFileName() + ", " + h.nodes.size() + " objects, " + h.flows.size() + " heat flows");
    if (gui) {
      try { Ui.browse(out.toUri().toString()); } catch (Throwable t) { log.line("open this file in a browser: " + out + " (" + reason(t) + ")"); }
    }
  }

  /** Regions and, when given, the reference temperature. False when cancelled. */
  boolean heatDialog(final List<Region> all, final HeatMap h) {
    return Ui.edt(() -> {
      JPanel list = new JPanel(new GridLayout(0, 1, 0, 2));
      list.setBackground(java.awt.Color.WHITE);
      List<javax.swing.JCheckBox> boxes = new ArrayList<>();
      for (Region r : all) {
        javax.swing.JCheckBox b = new javax.swing.JCheckBox(nm(r) + (isSolid(r) ? "  (solid)" : "  (fluid)"), true);
        b.setOpaque(false);
        boxes.add(b);
        list.add(b);
      }
      JScrollPane sp = new JScrollPane(list);
      sp.setPreferredSize(new java.awt.Dimension(420, Math.min(300, 30 + 26 * all.size())));
      JTextField ref = new JTextField(8);
      JPanel south = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 8));
      south.add(new JLabel("Reference temperature of fluid flows"));
      south.add(ref);
      south.add(new JLabel("\u00b0C (empty: coldest inlet)"));
      JPanel p = new JPanel(new BorderLayout(0, 6));
      p.add(new JLabel("Regions"), BorderLayout.NORTH);
      p.add(sp, BorderLayout.CENTER);
      p.add(south, BorderLayout.SOUTH);
      Object[] opts = {"Create heat map", "Cancel"};
      while (true) {
        int k = JOptionPane.showOptionDialog(Ui.owner(), p, Tool.HEAT.title, JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, opts, opts[0]);
        if (k != 0) return false;
        h.regions.clear();
        for (int i = 0; i < all.size(); i++) if (boxes.get(i).isSelected()) h.regions.add(all.get(i));
        String given = ref.getText().trim();
        double t = given.isEmpty() ? Double.NaN : Fmt.parse(given.replace(',', '.'));
        if (!h.regions.isEmpty() && (given.isEmpty() || !Double.isNaN(t))) {
          h.tref = t;
          return true;
        }
        JOptionPane.showMessageDialog(Ui.owner(), h.regions.isEmpty() ? "Select a region." : "Enter the reference temperature in \u00b0C, or leave it empty.");
      }
    });
  }

  /** Objects and heat flows of the heat map. STAR-CCM+ heat reports are positive when heat leaves the region; a flow is
   *  stored once, from 'a' to 'b' with a positive value. Temporary reports are used and removed again. */
  final class HeatMap {
    static final String HTR = "star.energy.HeatTransferReport", MASS = "star.flow.MassFlowReport",
        SUM = "star.base.report.SurfaceIntegralReport", AVG = "star.base.report.AreaAverageReport",
        FLOW_AVG = "star.flow.MassFlowAverageReport", VOL_SUM = "star.base.report.VolumeIntegralReport",
        VOL_AVG = "star.base.report.VolumeAverageReport", MIN = "star.base.report.MinReport", MAX = "star.base.report.MaxReport";

    final List<Region> regions = new ArrayList<>();
    double tref = Double.NaN;   // reference temperature of the fluid flows [C]; NaN: coldest inlet of each circuit

    final List<Map<String, Object>> nodes = new ArrayList<>();
    final Map<String, Map<String, Object>> byId = new HashMap<>();
    final List<Object[]> flows = new ArrayList<>();
    final List<String> notes = new ArrayList<>();

    final Map<String, Object> reports = new HashMap<>();   // temporary reports by type and field
    final List<Object> fields = new ArrayList<>();         // temporary field functions
    final Map<String, Integer> nameCount = new HashMap<>();
    final Map<String, Object> extConv = new HashMap<>();   // h (T wall - T ambient) on the external side, by temperature field
    final Map<String, Double> read = new HashMap<>();      // values already read
    final Map<String, String[]> source = new HashMap<>();  // report and field names in STAR-CCM+, by type and field
    final Map<Region, Reference> references = new LinkedHashMap<>();   // by first region of the circuit
    final Map<Region, Region> enclosure = new HashMap<>(); // first region of the radiation enclosure of each fluid region
    final Map<String, Object[]> radiating = new LinkedHashMap<>();   // surfaces with radiation: index of the flow, radiation object, name
    final Map<String, Object> box = new LinkedHashMap<>(), place = new LinkedHashMap<>();   // position: limits of the regions, centres of the boundaries
    final List<Object[]> pairs = new ArrayList<>();        // radiation between two surfaces: flow index of each, value, calculation

    // ------------------------------------------------------------------ values

    /** Value of a temporary report on one object, in SI units; null when STAR-CCM+ gives none. */
    Double val(String type, String field, Object part) {
      String key = type + "|" + field, at = key + "|" + path(part);
      if (read.containsKey(at)) return read.get(at);
      Double v = evaluate(key, type, field, part);
      read.put(at, v);
      return v;
    }

    Double evaluate(String key, String type, String field, Object part) {
      try {
        Object r = reports.get(key);
        if (r == null) {
          if (reports.containsKey(key)) return null;
          reports.put(key, null);
          Object ff = field == null ? null : extConv.containsKey(field) ? extConv.get(field) : fieldFunction(field);
          if (field != null && ff == null) return null;
          r = sim.getReportManager().createReport((Class) Class.forName(type));
          reports.put(key, r);
          if (ff != null) Reflect.invoke(r, "setFieldFunction", ff);
          source.put(key, new String[] {nm(r).replaceAll(" \\d+$", ""), ff == null ? null : nm(ff)});
          String unit = type.equals(MASS) ? "kg/s" : "one".equals(field) ? (type.equals(SUM) ? "m^2" : "m^3")
              : type.equals(HTR) || type.equals(SUM) || type.equals(VOL_SUM) ? "W"
              : "SpecificHeat".equals(field) ? "J/kg-K" : "ExternalHeatTransferCoefficient".equals(field) ? "W/m^2-K"
              : "BoundaryEmissivity".equals(field) ? "" : field != null && field.startsWith("pos/") ? "m" : "K";
          Object u = unit.isEmpty() ? null : sim.getUnitsManager().getObject(unit);
          if (u != null) try { Reflect.invoke(r, "setUnits", u); } catch (Throwable t) { /* 2D or other dimensions: preferred units */ }
        }
        Reflect.invoke(Reflect.invoke(r, "getParts"), "setObjects", part instanceof Collection ? part : Collections.singletonList(part));
        double v = ((star.base.report.Report) r).getReportMonitorValue();
        return Double.isNaN(v) || Double.isInfinite(v) ? null : Double.valueOf(v);
      } catch (Throwable t) {
        return null;
      }
    }

    double val0(String type, String field, Object part) {
      Double v = val(type, field, part);
      return v == null ? 0 : v;
    }

    static String path(Object part) {
      return part instanceof Boundary ? nm(((Boundary) part).getRegion()) + " > " + nm(part) : nm(part);
    }

    /** Calculation of a heat flow, shown and recalculated by the page: expression "x" of the inputs "v", definition "d" (int: surface
     *  integral, vint: volume integral), other ways to get the value "c", other quantities "i". A symbol is base_subscript. */
    final class Calc extends LinkedHashMap<String, Object> {
      final Map<String, Object> v = new LinkedHashMap<>();
      final List<Object> c = new ArrayList<>(), i = new ArrayList<>();

      Calc(String d, String x) {
        if (d != null) put("d", d);
        put("x", x);
        put("v", v);
      }

      /** Input read by a report. */
      Calc in(String sym, String name, String unit, String type, String field, Object part) {
        Double x = val(type, field, part);
        if (x == null) return this;
        String[] src = source.get(type + "|" + field);
        Map<String, Object> m = put(sym, name, unit, unit.equals("\u00b0C") ? celsius(x) : x);
        m.put("r", src[0]);
        if (src[1] != null) m.put("f", "one".equals(field) ? "1" : field.startsWith("conv/") ? CONV : src[1]);
        m.put("o", path(part));
        return this;
      }

      Map<String, Object> put(String sym, String name, String unit, Double x) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", name);
        m.put("u", unit);
        m.put("v", x);
        v.put(sym, m);
        return m;
      }

      Calc given(String sym, String name, String unit, Double x, String from) {
        put(sym, name, unit, x).put("r", from);
        return this;
      }

      /** Input that has its own calculation. */
      Calc from(String sym, String name, String unit, Double x, Calc k) {
        put(sym, name, unit, x).put("k", k);
        return this;
      }

      Calc total(Boundary b) { return in("Q_tot", "Total heat flow", "W", HTR, null, b); }
      Calc area(Object b) { return in("A", "Area", "m\u00b2", SUM, "one", b); }

      /** Second way to get the value; "tol" is the accepted relative gap. */
      Calc check(String x, String name, double tol) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("x", x);
        m.put("n", name);
        m.put("tol", tol);
        c.add(m);
        put("c", c);
        return this;
      }

      Calc info(String x, String name, String unit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("x", x);
        m.put("n", name);
        m.put("u", unit);
        i.add(m);
        put("i", i);
        return this;
      }
    }

    static final String CONV = "h x (wall temperature - ambient temperature)";

    /** Second value of one part of the heat flow on the fluid side: the total less the other part. On an interface the total also
     *  has the external radiation, and it is read on the solid side when there is one. */
    void rest(Calc k, Boundary b, Boundary solid, String part, String what) {
      k.total(b);
      boolean two = isInterfaceBoundary(b) && outerRadiation(b) != 0, other = k.v.containsKey(part);
      if (two) k.in("Q_ext", "Radiation from the outside to the wall", "W", SUM, "ExternalBoundaryRadiationHeatFlux", b);
      if (solid != null) k.in("Q_2", "Total heat flow on the side of " + nm(solid.getRegion()), "W", HTR, null, solid);
      k.check((solid != null ? "-Q_2" : "Q_tot") + (other ? " - " + part : "") + (two ? " - Q_ext" : ""),
          (solid != null ? "From the solid side" : "From the total") + (other || two ? ", less " + (other ? what : "external radiation") : ""), 0.02);
    }

    /** Convection on the inner side of a fluid boundary. */
    Calc inner(Region r, Boundary b, boolean cond, Boundary solid) {
      Calc k = new Calc(cond ? "int(q_cond)" : null, cond ? "Q_cond" : "Q_tot - Q_rad");
      if (cond) k.in("Q_cond", "Heat conducted at the wall", "W", SUM, "BoundaryConductionHeatFlux", b);
      k.in("Q_rad", "Net radiation at the wall", "W", SUM, "BoundaryRadiationHeatFlux", b);
      if (cond) rest(k, b, solid, "Q_rad", "radiation");
      k.total(b).area(b)
          .in("T_w", "Mean wall temperature", "\u00b0C", AVG, "Temperature", b).in("T_f", "Mean temperature of " + nm(r), "\u00b0C", VOL_AVG, "Temperature", r);
      return k.info((cond ? "Q_cond" : "(Q_tot - Q_rad)") + "/A", "Mean heat flux", "W/m\u00b2")
          .info((cond ? "Q_cond" : "(Q_tot - Q_rad)") + "/(A*(T_f - T_w))", "h based on the mean temperatures", "W/m\u00b2K");
    }

    /** Radiation on the fluid side of a boundary. */
    Calc radiation(Boundary b, boolean wall, Boundary solid) {
      Calc k = new Calc("int(q_rad)", "Q_rad").in("Q_rad", "Net radiation at the wall", "W", SUM, "BoundaryRadiationHeatFlux", b);
      if (wall) rest(k.in("Q_cond", "Heat conducted at the wall", "W", SUM, "BoundaryConductionHeatFlux", b), b, solid, "Q_cond", "convection");
      return k.area(b).info("Q_rad/A", "Mean heat flux", "W/m\u00b2");
    }

    /** Heat carried by a fluid through a boundary, relative to the reference temperature. */
    Calc fluid(Region r, Boundary b) {
      Reference z = references.get(first(r));
      Calc k = new Calc(null, "Q_tot - mdot*h_0").total(b).in("mdot", "Mass flow", "kg/s", MASS, null, b);
      if (z == null) return flowTemperature(k.given("h_0", "Enthalpy at 0 K", "J/kg", 0.0, "No inlet or outlet"), "T", b);
      k.from("h_0", "Enthalpy at " + Fmt.lit(Math.rint(100 * z.t) / 100) + " \u00b0C", "J/kg", z.h, z.calc);
      z.temperature(z.heat(flowTemperature(k, "T", b), "c_p", "T", b));
      if (isInterfaceBoundary(b)) k.info("mdot*c_p*(T - T_ref)", "Heat flow from the mean temperature", "W");   // T is not the one of the incoming side
      else if (b != z.from) k.check("mdot*c_p*(T - T_ref)", "From the mass flow and mean temperature", 0.05);
      if (b == z.from) k.put("note", Double.isNaN(tref) ? "The other fluid flows are counted from this one, so its heat is 0." : "h_0 is worked out on this boundary, so there is no second calculation.");
      return k;
    }

    Calc flowTemperature(Calc k, String sym, Boundary b) {
      Double t = val(FLOW_AVG, "Temperature", b);
      boolean flow = t != null && t > 0;
      return k.in(sym, flow ? "Mean temperature of the flow" : "Mean temperature on the surface", "\u00b0C", flow ? FLOW_AVG : AVG, "Temperature", b);
    }

    Double celsius(Double k) { return k == null ? null : Double.valueOf(k - 273.15); }

    void clean() {
      List<Object> rs = new ArrayList<>(reports.values());
      rs.removeIf(x -> x == null);
      reports.clear();
      try { if (!rs.isEmpty()) sim.getReportManager().removeObjects((Collection) rs); } catch (Throwable t) { log.na("temporary reports of the heat map", t); }
      try { if (!fields.isEmpty()) sim.getFieldFunctionManager().removeObjects((Collection) fields); } catch (Throwable t) { log.na("temporary field function of the heat map", t); }
      fields.clear();
    }

    // ------------------------------------------------------------------ objects and flows

    Map<String, Object> node(String id, String kind, String title, String sub, Double tC) {
      Map<String, Object> n = byId.get(id);
      if (n != null) return n;
      n = new LinkedHashMap<>();
      n.put("id", id);
      n.put("kind", kind);
      n.put("t", title);
      n.put("s", sub);
      n.put("T", tC);
      byId.put(id, n);
      nodes.add(n);
      return n;
    }

    /** The calculation gives the flow from a to b; its sign "s" is -1 when the heat goes the other way. */
    void flow(String a, String b, String type, double v, Calc k) {
      if (Math.abs(v) < 1e-9) return;
      k.put("s", v > 0 ? 1 : -1);
      flows.add(v > 0 ? new Object[] {a, b, type, v, k} : new Object[] {b, a, type, -v, k});
    }

    /** Heat "q" carried by a fluid out of a region. The flow of the reference inlet is kept with the value 0, to show its arrow. */
    void stream(Region r, Boundary b, String to, double q, Calc k) {
      Reference z = references.get(first(r));
      double m = val0(MASS, null, b), v = z == null ? q : q - m * z.h;
      if (m == 0 || Math.abs(v) > 1e-9 * Math.max(1, Math.abs(q))) {
        flow(rid(r), to, "air", v, k);
        return;
      }
      k.put("s", m > 0 ? 1 : -1);
      flows.add(m > 0 ? new Object[] {rid(r), to, "air", 0.0, k} : new Object[] {to, rid(r), "air", 0.0, k});
    }

    String rid(Region r) { return "region/" + nm(r); }
    String bid(Boundary b) { return "boundary/" + nm(b.getRegion()) + "/" + nm(b); }

    Region first(Region r) {
      Region f = enclosure.get(r);
      return f == null || f == r ? r : first(f);
    }

    /** Radiation exchange between the surfaces of a fluid region and of those joined to it by open interfaces. */
    String hub(Region r) {
      Region f = first(r);
      int n = 0;
      for (Region x : regions) if (first(x) == f) n++;
      String id = "radiation/" + nm(f);
      node(id, "rad", "Radiation in " + nm(f), n > 1 ? "Surface to surface, " + n + " regions" : "Surface to surface", null);
      return id;
    }

    /** Net radiation of a surface on the fluid side. */
    void radiates(Region r, Boundary b, String to, double rad, Calc k) {
      int n = flows.size();
      flow(hub(r), to, "rad", rad, k);
      if (flows.size() > n) radiating.put(surface(b), new Object[] {n, hub(r), byId.get(to).get("t")});
    }

    /** Name of a boundary in the table of the S2S solver. */
    String surface(Boundary b) { return nm(b.getRegion()) + ":" + nm(b); }

    /** True for an interface between two fluid regions that lets the fluid through. */
    boolean open(Object itf, Region a, Region b, Boundary side) {
      if (isSolid(a) || isSolid(b)) return false;
      String type = cls(Reflect.tryCall(itf, "getInterfaceType"));
      return val0(MASS, null, side) != 0 || !type.contains("Contact") && !type.contains("Baffle");
    }

    void enclosures() {
      for (Object i : sim.getInterfaceManager().getObjects()) {
        Object a = Reflect.tryCall(i, "getBoundary0"), b = Reflect.tryCall(i, "getBoundary1");
        if (!(a instanceof Boundary) || !(b instanceof Boundary)) continue;
        Region r = ((Boundary) a).getRegion(), s = ((Boundary) b).getRegion();
        if (r != s && regions.contains(r) && regions.contains(s) && open(i, r, s, (Boundary) a) && first(r) != first(s)) enclosure.put(first(s), first(r));
      }
    }

    /** Boundary name, with its region when the name is used more than once. */
    String title(Boundary b) {
      Integer n = nameCount.get(nm(b));
      return n != null && n > 1 ? nm(b.getRegion()) + ": " + nm(b) : nm(b);
    }

    static String kg(double m) { return String.format(Locale.ROOT, "%.3g kg/s", Math.abs(m)); }

    /** Selected element of an option of an object, e.g. "CONVECTION"; "" when it has no such option. */
    String option(Object o, String cls) {
      try {
        for (Object x : Reflect.items(Reflect.invoke(Reflect.invoke(o, "getConditions"), "getObjects"))) {
          if (x.getClass().getName().equals(cls)) return String.valueOf(Reflect.invoke(x, "getSelectedElement"));
        }
      } catch (Throwable t) { /* no conditions */ }
      return "";
    }

    Object continuum(Region r) {
      try { return r.getPhysicsContinuum(); } catch (Throwable t) { return null; }
    }

    // ------------------------------------------------------------------ reading

    void read() {
      externalConvection();
      List<Region> use = new ArrayList<>();
      for (Region r : regions) {
        Double t = val(VOL_AVG, "Temperature", r);
        if (t == null) {
          notes.add(nm(r) + " is not shown: it has no temperature.");
          continue;
        }
        Map<String, Object> n = node(rid(r), "region", nm(r), isSolid(r) ? "Solid" : "Fluid", celsius(t));
        n.put("solid", isSolid(r));
        double gen = val0(VOL_SUM, "UserSpecifiedEnergySource", r);
        n.put("gen", gen);
        if (gen != 0) n.put("calc", new Calc("vint(q_src)", "Q_src").in("Q_src", "Heat source in the volume", "W", VOL_SUM, "UserSpecifiedEnergySource", r)
            .in("V", "Volume", "m\u00b3", VOL_SUM, "one", r).info("Q_src/V", "Heat per volume", "W/m\u00b3"));
        use.add(r);
        for (Boundary b : r.getBoundaryManager().getBoundaries()) if (!isInterfaceBoundary(b)) nameCount.merge(nm(b), 1, Integer::sum);
      }
      regions.clear();
      regions.addAll(use);
      enclosures();
      reference();
      for (Region r : regions) for (Boundary b : r.getBoundaryManager().getBoundaries()) if (!isInterfaceBoundary(b)) boundary(r, b);
      for (Object i : sim.getInterfaceManager().getObjects()) {
        try { interfaceFlows(i); } catch (Throwable t) { notes.add("Interface " + nm(i) + " is left out: " + reason(t) + "."); }
      }
      for (Region r : regions) absorbed(r);
      exchanges();
      try { positions(); } catch (Throwable t) {
        box.clear();
        log.na("positions of the regions", t);
      }
    }

    /** h (T wall - T ambient) as a temporary field function, for the external side of walls. */
    void externalConvection() {
      try {
        UserFieldFunction f = sim.getFieldFunctionManager().createFieldFunction();   // area and volume as integrals of 1
        fields.add(f);
        f.setPresentationName("simkit_heat_map_one");
        f.setFunctionName("simkit_heat_map_one");
        f.setDefinition("1");
        extConv.put("one", f);
      } catch (Throwable t) { log.na("unit field", t); }
      if (fieldFunction("ExternalHeatTransferCoefficient") == null || fieldFunction("AmbientTemperature") == null) return;
      for (String tw : new String[] {"ExternalTemperature", "Temperature"}) {
        if (fieldFunction(tw) == null) continue;
        try {
          UserFieldFunction f = sim.getFieldFunctionManager().createFieldFunction();
          fields.add(f);
          String name = "simkit_heat_map_" + tw;
          f.setPresentationName(name);
          f.setFunctionName(name);
          f.setDimensions(Dimensions.Builder().power(1).length(-2).build());
          f.setDefinition("${ExternalHeatTransferCoefficient} * (${" + tw + "} - ${AmbientTemperature})");
          extConv.put("conv/" + tw, f);
        } catch (Throwable t) { log.na("external convection field", t); }
      }
    }

    /** Reference of the fluid flows of one circuit (fluid regions joined by a flow): a flow is m (h - h0), and the balance of a
     *  region does not depend on h0. h0 is the enthalpy at the coldest inlet. For another temperature, the mean specific heat
     *  between the two gives the difference. */
    final class Reference {
      final Boundary from;
      final double t, h;        // [C], [J/kg]
      final SpecificHeat cp;    // null when it does not depend on the temperature alone
      final boolean constant;
      final Calc calc;

      Reference(Boundary b, double tb) {
        from = b;
        t = Double.isNaN(tref) ? tb : tref;
        Object m = cpMethod(continuum(b.getRegion()));
        constant = cls(m).startsWith("Constant");
        cp = constant ? null : specificHeat(m, b, tb);
        calc = new Calc(null, Double.isNaN(tref) ? "Q_r/mdot_r" : "Q_r/mdot_r - c_pr*(T_r - T_ref)").in("Q_r", "Total heat flow", "W", HTR, null, b)
            .in("mdot_r", "Mass flow", "kg/s", MASS, null, b);
        double h = val0(HTR, null, b) / val0(MASS, null, b);
        if (!Double.isNaN(tref)) {
          h -= number(heat(flowTemperature(calc, "T_r", b), "c_pr", "T_r", b), "c_pr") * (tb - tref);
          if (cp == null && !constant) notes.add(nm(continuum(b.getRegion())) + ": the specific heat is taken as constant between " + title(b) + " and the reference temperature.");
        }
        this.h = h;
        temperature(calc);
      }

      double number(Calc k, String sym) { return (Double) ((Map) k.v.get(sym)).get("v"); }

      Calc temperature(Calc k) {
        if (!Double.isNaN(tref)) return k.given("T_ref", "Reference temperature", "\u00b0C", tref, "Set when the map was made");
        flowTemperature(k, "T_ref", from);
        ((Map) k.v.get("T_ref")).put("n", "Reference temperature, " + title(from));
        return k;
      }

      /** Mean specific heat between the reference temperature and that of a boundary, the input "tSym" of the calculation. */
      Calc heat(Calc k, String sym, String tSym, Boundary b) {
        double x = number(k, tSym);
        if (cp != null && Math.abs(x - t) > 1e-3) {
          double i = cp.integral(t + 273.15, x + 273.15);
          Calc c = new Calc((tSym.equals("T") ? "intT" : "intTr") + "(c_p)/(" + tSym + " - T_ref)", "I_cp/(" + tSym + " - T_ref)")
              .given("I_cp", "Integral of the specific heat", "J/kg", i, cp.text);
          c.v.put(tSym, k.v.get(tSym));
          return k.from(sym, "Mean specific heat between the two temperatures", "J/kg K", i / (x - t), temperature(c));
        }
        Double here = val(AVG, "SpecificHeat", b), ref = val(AVG, "SpecificHeat", from);
        if (constant || cp != null || b == from || !Double.isNaN(tref) || here == null || ref == null) {
          return k.in(sym, "Mean specific heat", "J/kg K", AVG, "SpecificHeat", b);
        }
        return k.from(sym, "Mean specific heat", "J/kg K", (here + ref) / 2, new Calc(null, "(c_p1 + c_p2)/2")
            .in("c_p1", "Specific heat on this boundary", "J/kg K", AVG, "SpecificHeat", b).in("c_p2", "Specific heat at the reference temperature", "J/kg K", AVG, "SpecificHeat", from));
      }
    }

    void reference() {
      Map<Region, List<Boundary>> open = new LinkedHashMap<>();
      for (Region r : regions) {
        if (isSolid(r)) continue;
        for (Boundary b : r.getBoundaryManager().getBoundaries()) {
          if (val0(MASS, null, b) != 0 && val(HTR, null, b) != null && flowTemperature(b) != null && val(AVG, "SpecificHeat", b) != null) {
            open.computeIfAbsent(first(r), x -> new ArrayList<>()).add(b);
          }
        }
        Object c = continuum(r);
        for (Object m : Reflect.items(Reflect.tryCall(Reflect.tryCall(c, "getModelManager"), "getObjects"))) {
          if (cls(m).matches(".*(MultiComponent|Combustion|Reacting|Flamelet|EddyBreakUp).*") && !notes.toString().contains(nm(c) + ":")) {
            notes.add(nm(c) + ": fluid flows include the heat of formation, so compare them only where the composition is the same.");
          }
        }
      }
      Set<Boundary> inner = new HashSet<>();   // both sides in the map
      for (Object i : sim.getInterfaceManager().getObjects()) {
        Object a = Reflect.tryCall(i, "getBoundary0"), b = Reflect.tryCall(i, "getBoundary1");
        if (a instanceof Boundary && b instanceof Boundary && regions.contains(((Boundary) a).getRegion()) && regions.contains(((Boundary) b).getRegion())) {
          inner.add((Boundary) a);
          inner.add((Boundary) b);
        }
      }
      for (Map.Entry<Region, List<Boundary>> e : open.entrySet()) {
        double most = 0;
        for (Boundary b : e.getValue()) most = Math.max(most, Math.abs(val0(MASS, null, b)));
        Boundary from = null;
        for (int pass = 0; pass < 2 && from == null; pass++) {   // without an inlet, any boundary with a flow
          for (Boundary b : e.getValue()) {
            double m = val0(MASS, null, b);
            if (Math.abs(m) < 1e-3 * most || pass == 0 && (m > 0 || inner.contains(b))) continue;
            if (from == null || flowTemperature(b) < flowTemperature(from)) from = b;
          }
        }
        references.put(e.getKey(), new Reference(from, celsius(flowTemperature(from))));
      }
    }

    /** Method of the specific heat in the material of a continuum; null for a mixture. */
    Object cpMethod(Object continuum) {
      for (Object m : Reflect.items(Reflect.tryCall(Reflect.tryCall(continuum, "getModelManager"), "getObjects"))) {
        for (Object p : Reflect.items(Reflect.tryCall(Reflect.tryCall(Reflect.tryCall(m, "getMaterial"), "getMaterialProperties"), "getObjects"))) {
          if (cls(p).equals("SpecificHeatProperty")) return Reflect.tryCall(p, "getMethod");
        }
      }
      return null;
    }

    /** Specific heat as a polynomial or a table of the temperature; null for another method, or when it does not give the value of
     *  STAR-CCM+ on the boundary "b". */
    SpecificHeat specificHeat(Object method, Boundary b, double tb) {
      SpecificHeat c = null;
      try {
        if (Reflect.has(method, "getPolynomial")) c = new SpecificHeat(Reflect.invoke(method, "getPolynomial"));
        else if (Reflect.has(method, "getInterpolationTable")) c = new SpecificHeat(Reflect.invoke(method, "getInterpolationTable"), (Table) Reflect.invoke(method, "getTable"));
        else return null;
        double own = c.at(tb + 273.15), star = val(AVG, "SpecificHeat", b);
        if (Math.abs(own - star) <= 0.02 * star) return c;
        log.line("  specific heat of " + nm(continuum(b.getRegion())) + " on " + path(b) + ": " + Fmt.num(own) + " from the material, " + Fmt.num(star) + " in STAR-CCM+");
      } catch (Throwable t) { log.na("specific heat of " + nm(continuum(b.getRegion())), t); }
      return null;
    }

    /** Specific heat [J/kg K] by temperature interval [K]: sum of a T^e. It is constant outside the intervals, as in STAR-CCM+. */
    final class SpecificHeat {
      final List<double[]> limits = new ArrayList<>(), a = new ArrayList<>(), e = new ArrayList<>();
      final String text;

      SpecificHeat(Object p) throws Exception {
        List<?> range = (List<?>) Reflect.invoke(p, "getIntervalRanges"), n = (List<?>) Reflect.invoke(p, "getNumberOfCoefficients"),
            c = (List<?>) Reflect.invoke(p, "getCoefficients"), x = (List<?>) Reflect.invoke(p, "getExponents");
        StringBuilder s = new StringBuilder("Polynomial of the material, T in K: ");
        for (int i = 0, k = 0; i < n.size(); i++) {
          double[] ai = new double[((Number) n.get(i)).intValue()], ei = new double[ai.length];
          for (int j = 0; j < ai.length; j++, k++) {
            ai[j] = ((Number) c.get(k)).doubleValue();
            ei[j] = x.size() == c.size() ? ((Number) x.get(k)).doubleValue() : j;
            if (ai[j] != 0) s.append(j == 0 ? ai[j] < 0 ? "\u2212" : "" : ai[j] < 0 ? " \u2212 " : " + ").append(Fmt.lit(Math.abs(ai[j]))).append(power(ei[j]));
          }
          double[] l = {((Number) range.get(i)).doubleValue(), ((Number) range.get(i + 1)).doubleValue()};
          s.append(" from ").append(Fmt.lit(l[0])).append(" to ").append(Fmt.lit(l[1])).append(" K").append(i + 1 < n.size() ? "; " : "");
          limits.add(l);
          a.add(ai);
          e.add(ei);
        }
        text = s.toString();
      }

      /** Table with a linear variation between two temperatures. */
      SpecificHeat(Object o, Table table) throws Exception {
        List<String> names = new ArrayList<>(table.getDataSets());
        int x = names.indexOf(Reflect.invoke(o, "getT")), y = names.indexOf(Reflect.invoke(o, "getData"));
        TreeMap<Double, Double> v = new TreeMap<>();
        for (int i = 0; i < table.getRowCount(); i++) v.put(Fmt.parse(String.valueOf(table.getValueAt(i, x))), Fmt.parse(String.valueOf(table.getValueAt(i, y))));
        Map.Entry<Double, Double> p = null;
        for (Map.Entry<Double, Double> q : v.entrySet()) {
          if (p != null) {
            double slope = (q.getValue() - p.getValue()) / (q.getKey() - p.getKey());
            limits.add(new double[] {p.getKey(), q.getKey()});
            a.add(new double[] {p.getValue() - slope * p.getKey(), slope});
            e.add(new double[] {0, 1});
          }
          p = q;
        }
        text = "Table " + nm(table) + " of the material: " + v.size() + " temperatures from " + Fmt.lit(v.firstKey()) + " to " + Fmt.lit(v.lastKey()) + " K, linear in between";
      }

      String power(double x) {
        if (x == 0) return "";
        if (x == 1) return " T";
        return x > 0 && x < 10 && x == Math.rint(x) ? " T" + "\u2070\u00b9\u00b2\u00b3\u2074\u2075\u2076\u2077\u2078\u2079".charAt((int) x) : " T^" + Fmt.lit(x);
      }

      double at(double t) {
        t = Math.max(limits.get(0)[0], Math.min(limits.get(limits.size() - 1)[1], t));
        int i = 0;
        while (i < limits.size() - 1 && t > limits.get(i)[1]) i++;
        double s = 0;
        for (int j = 0; j < a.get(i).length; j++) s += a.get(i)[j] * Math.pow(t, e.get(i)[j]);
        return s;
      }

      double integral(double from, double to) {
        if (to < from) return -integral(to, from);
        double low = limits.get(0)[0], high = limits.get(limits.size() - 1)[1];
        double s = at(low) * Math.max(0, Math.min(to, low) - from) + at(high) * Math.max(0, to - Math.max(from, high));
        for (int i = 0; i < limits.size(); i++) {
          double x = Math.max(from, limits.get(i)[0]), y = Math.min(to, limits.get(i)[1]);
          if (y <= x) continue;
          for (int j = 0; j < a.get(i).length; j++) {
            double n = e.get(i)[j] + 1;
            s += a.get(i)[j] * (n == 0 ? Math.log(y / x) : (Math.pow(y, n) - Math.pow(x, n)) / n);
          }
        }
        return s;
      }
    }

    Double flowTemperature(Boundary b) {
      Double t = val(FLOW_AVG, "Temperature", b);
      return t != null && t > 0 ? t : val(AVG, "Temperature", b);
    }

    void boundary(Region r, Boundary b) {
      String type = cls(b.getBoundaryType());
      if (type.contains("Symmetry") || type.contains("Axis")) return;
      Double q = val(HTR, null, b);
      if (q == null) {
        if (!inInterface(b)) notes.add(title(b) + " is not shown: STAR-CCM+ gives no heat flow for it.");
        return;
      }
      double rad = isSolid(r) ? 0 : val0(SUM, "BoundaryRadiationHeatFlux", b);
      if (type.contains("Wall")) wall(r, b, q, rad);
      else inletOutlet(r, b, q, rad, type);
    }

    void inletOutlet(Region r, Boundary b, double q, double rad, String type) {
      double m = val0(MASS, null, b);
      Map<String, Object> n = node(bid(b), "bc", title(b), kg(m), celsius(flowTemperature(b)));
      n.put("reg", rid(r));
      n.put("m", -m);
      n.put("opt", typeTitle(type) + (m > 0 && type.contains("Inlet") ? ", flow going out" : m < 0 && type.contains("Outlet") ? ", flow coming in" : ""));
      n.put("as", "flow");
      stream(r, b, bid(b), q, fluid(r, b));
      if (rad != 0) radiates(r, b, bid(b), rad, radiation(b, false, null));
    }

    /** Wall: the thermal option gives the type of exchange on the outside. */
    void wall(Region r, Boundary b, double q, double rad) {
      String opt = option(b, "star.energy.WallThermalOption");
      if (opt.equals("HEAT_FLUX") || opt.equals("HEAT_SOURCE")) {
        heated(r, b, q, rad, opt);
        return;
      }
      boolean solid = isSolid(r), outside = opt.contains("CONVECTION") || opt.contains("RADIATION")
          || opt.equals("ADIABATIC") && outerRadiation(b) != 0;   // an adiabatic wall can still radiate on its external side
      Double t = celsius(val(AVG, "Temperature", b));
      if (opt.equals("ADIABATIC") && rad == 0 && Math.abs(q) < 1e-6) return;
      String from = rid(r);
      if (!solid) {
        boolean balanced = outside || opt.equals("ADIABATIC");
        Map<String, Object> n = node(bid(b), balanced ? "wall" : "bc", title(b), balanced ? "Wall" : words(opt, false), t);
        n.put("reg", rid(r));
        n.put("opt", words(opt, outerRadiation(b) != 0));
        Double cond = val(SUM, "BoundaryConductionHeatFlux", b);
        flow(rid(r), bid(b), "conv", cond == null ? q - rad : cond, inner(r, b, cond != null, null));
        if (rad != 0) radiates(r, b, bid(b), rad, radiation(b, true, null));
        from = bid(b);
      }
      if (outside) {
        external(r, b, from, q, opt);
      } else if (solid) {
        Map<String, Object> n = node(bid(b), "bc", title(b), words(opt, false), t);
        n.put("reg", rid(r));
        n.put("opt", words(opt, false));
        imposed(b, q);
      }
    }

    /** Wall with a fixed heat flux or heat input: the wall is a heat source, or a heat sink, for what is on its two sides. */
    void heated(Region r, Boundary b, double q, double rad, String opt) {
      double outer = outerRadiation(b), gen = outer - q;
      if (Math.abs(gen) < 1e-6) gen = 0;
      if (gen == 0 && outer == 0 && rad == 0 && Math.abs(q) < 1e-6) return;
      Map<String, Object> n = node(bid(b), "wall", title(b), opt.equals("HEAT_FLUX") ? "Heat flux" : "Heat input", celsius(val(AVG, "Temperature", b)));
      n.put("reg", rid(r));
      n.put("opt", words(opt, outer != 0));
      boolean solid = isSolid(r);
      Double cond = val(SUM, "BoundaryConductionHeatFlux", b);
      if (gen != 0) {
        Calc k = new Calc(null, outer == 0 ? "-Q_tot" : "-Q_tot - Q_ext").total(b);
        if (outer != 0) k.in("Q_ext", "Radiation from the outside to the wall", "W", SUM, "ExternalBoundaryRadiationHeatFlux", b);
        if (cond != null) {
          k.in("Q_cond", "Heat conducted at the wall", "W", SUM, "BoundaryConductionHeatFlux", b);
          if (rad != 0) k.in("Q_rad", "Net radiation at the wall", "W", SUM, "BoundaryRadiationHeatFlux", b);
          k.check("-Q_cond" + (rad != 0 ? " - Q_rad" : "") + (outer != 0 ? " - Q_ext" : ""), "From the parts of the heat flow", 0.02);
        }
        n.put("gen", gen);
        n.put("calc", k.area(b).info((outer == 0 ? "-Q_tot" : "(-Q_tot - Q_ext)") + "/A", "Mean heat flux", "W/m\u00b2"));
      }
      if (solid) imposed(b, q);
      else {
        flow(rid(r), bid(b), "conv", cond == null ? q - rad : cond, inner(r, b, cond != null, null));
        if (rad != 0) radiates(r, b, bid(b), rad, radiation(b, true, null));
      }
      if (outer != 0) external(r, b, bid(b), outer, opt);
    }

    /** Heat between a solid and a wall with a fixed temperature, heat flux or heat input. */
    void imposed(Boundary b, double q) {
      flow(rid(b.getRegion()), bid(b), "imp", q, new Calc(null, "Q_tot").total(b)
          .in("Q_cond", "Heat conducted at the wall", "W", SUM, "BoundaryConductionHeatFlux", b).area(b)
          .in("T_w", "Mean wall temperature", "\u00b0C", AVG, "Temperature", b)
          .check("Q_cond", "From the conduction at the wall", 0.02).info("Q_tot/A", "Mean heat flux", "W/m\u00b2"));
    }

    /** Thermal condition of a wall in plain words. */
    String words(String opt, boolean radiates) {
      switch (opt) {
        case "TEMPERATURE": return "Fixed temperature";
        case "HEAT_FLUX": return "Fixed heat flux" + (radiates ? ", radiates to the surroundings" : "");
        case "HEAT_SOURCE": return "Fixed heat input" + (radiates ? ", radiates to the surroundings" : "");
        case "ADIABATIC": return radiates ? "Insulated, radiates to the surroundings" : "Insulated";
        case "CONVECTION": case "CONVECTION_RADIATION": return radiates ? "Convection and radiation to the outside" : "Convection to the outside";
        case "RADIATION": return "Radiation to the surroundings";
        case "": return "Wall";
        default: return opt.charAt(0) + opt.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
      }
    }

    /** External side of a wall: convection h A (Tw - Tamb) and radiation. The radiation is the STAR-CCM+ value, else the rest of
     *  the total. A gap above 2 % between the sum and the total is noted. */
    void external(Region r, Boundary b, String from, double q, String opt) {
      Double rad = outerRadiation(b), conv = opt.contains("CONVECTION") ? val(SUM, "conv/ExternalTemperature", b) : Double.valueOf(0);
      if (conv == null) conv = val(SUM, "conv/Temperature", b);   // no external temperature without a wall resistance
      String convField = val(SUM, "conv/ExternalTemperature", b) != null ? "conv/ExternalTemperature" : "conv/Temperature";
      boolean hasConv = opt.contains("CONVECTION"), convRead = conv != null, radRead = rad != 0;
      if (rad == 0) {
        rad = opt.contains("RADIATION") && conv != null ? q - conv : 0;
      }
      if (conv == null) conv = q - rad;
      if (Math.abs(conv + rad - q) > 0.02 * Math.max(Math.abs(q), Math.max(Math.abs(conv), Math.abs(rad)))) {
        notes.add(String.format(Locale.ROOT, "%s: convection %.4g W and radiation %.4g W outside do not add up to the total of %.4g W.", title(b), conv, rad, q));
      }
      if (opt.contains("CONVECTION")) {
        Double h = val(AVG, "ExternalHeatTransferCoefficient", b);
        env(r, b, "ambient", h == null ? "" : String.format(Locale.ROOT, "h = %.3g W/m\u00b2K", h), celsius(val(AVG, "AmbientTemperature", b)), words(opt, rad != 0));
        String tw = convField.substring(5);
        Calc k = new Calc(convRead ? "int(h*(T_w - T_amb))" : null, convRead ? "Q_conv" : radRead ? "Q_tot + Q_ext" : "Q_tot");
        if (convRead) k.in("Q_conv", "Heat lost by convection outside", "W", SUM, convField, b);
        k.in("h", "Heat transfer coefficient outside", "W/m\u00b2K", AVG, "ExternalHeatTransferCoefficient", b).area(b)
            .in("T_w", tw.equals("Temperature") ? "Mean wall temperature" : "Mean temperature of the outer face", "\u00b0C", AVG, tw, b)
            .in("T_amb", "Ambient temperature", "\u00b0C", AVG, "AmbientTemperature", b).total(b);
        if (radRead) k.in("Q_ext", "Radiation from the outside to the wall", "W", SUM, "ExternalBoundaryRadiationHeatFlux", b);
        k.check("h*A*(T_w - T_amb)", "From the mean values", 0.02);
        if (convRead) k.check(radRead ? "Q_tot + Q_ext" : "Q_tot", radRead ? "From the total, less radiation" : "From the total", 0.02);
        flow(from, bid(b) + "/ambient", "conv", conv, k.info("Q_conv/A", "Mean heat flux", "W/m\u00b2"));
      }
      if (rad != 0) {
        env(r, b, "surroundings", "Radiation", null, words(opt, true));
        Calc k = new Calc(radRead ? "-int(q_ext)" : null, radRead ? "-Q_ext" : "Q_tot - Q_conv").total(b);
        if (radRead) k.in("Q_ext", "Radiation from the outside to the wall", "W", SUM, "ExternalBoundaryRadiationHeatFlux", b);
        if (hasConv && convRead) k.in("Q_conv", "Heat lost by convection outside", "W", SUM, convField, b);
        if (radRead && (hasConv ? convRead : !opt.startsWith("HEAT_"))) k.check(hasConv ? "Q_tot - Q_conv" : "Q_tot", hasConv ? "From the total, less convection" : "From the total", 0.02);
        flow(from, bid(b) + "/surroundings", "rad", rad, k.area(b).in("T_w", "Mean wall temperature", "\u00b0C", AVG, "Temperature", b)
            .info(radRead ? "-Q_ext/A" : "(Q_tot - Q_conv)/A", "Mean heat flux", "W/m\u00b2"));
      }
    }

    /** Radiation leaving on the external side. The STAR-CCM+ field is positive towards the wall. */
    double outerRadiation(Boundary b) {
      double v = val0(SUM, "ExternalBoundaryRadiationHeatFlux", b);
      return v == 0 ? 0 : -v;
    }

    void env(Region r, Boundary b, String what, String sub, Double tC, String opt) {
      Map<String, Object> n = node(bid(b) + "/" + what, "bc", (isInterfaceBoundary(b) ? nm(b).replaceAll("^.*\\[(.*)\\]$", "$1") : title(b)) + ", " + what, sub, tC);
      n.put("reg", rid(r));
      n.put("opt", opt);
      n.put("as", "outside");
    }

    /** Interface between two regions, read on its interface boundaries. */
    void interfaceFlows(Object i) throws Exception {
      if (!Reflect.has(i, "getBoundary0") || !Reflect.has(i, "getBoundary1")) return;
      Boundary[] b = {(Boundary) Reflect.invoke(i, "getBoundary0"), (Boundary) Reflect.invoke(i, "getBoundary1")};
      Region[] r = {b[0].getRegion(), b[1].getRegion()};
      String src = option(i, "star.energy.EnergyUserSurfaceSourceOption");
      boolean inside = r[0] == r[1], fixed = option(i, "star.energy.ContactInterfaceThermalOption").equals("SPECIFIED_TEMPERATURE"),
          source = fixed || !src.isEmpty() && !src.equals("NONE");
      if (inside && !source && (open(i, r[0], r[1], b[0]) || val0(SUM, "BoundaryRadiationHeatFlux", b[0]) == 0 && val0(SUM, "BoundaryRadiationHeatFlux", b[1]) == 0)) return;
      boolean[] in = {regions.contains(r[0]), regions.contains(r[1])};
      if (!in[0] && !in[1]) return;
      Double[] q = new Double[2];
      for (int k = 0; k < 2; k++) if (in[k]) q[k] = val(HTR, null, b[k]);
      if ((in[0] && q[0] == null) || (in[1] && q[1] == null)) {
        notes.add("Interface " + nm(i) + " is not shown: STAR-CCM+ gives no heat flow for it.");
        return;
      }
      String face = "interface/" + nm(i);
      if (!in[0] || !in[1]) {
        int k = in[0] ? 0 : 1;
        Map<String, Object> n = node(face, "bc", nm(i), "To " + nm(r[1 - k]), null);
        n.put("reg", rid(r[k]));
        n.put("opt", "Interface to a region left out of the map");
        if (open(i, r[0], r[1], b[0])) {
          double m = val0(MASS, null, b[k]), rad = val0(SUM, "BoundaryRadiationHeatFlux", b[k]);
          n.put("T", celsius(flowTemperature(b[k])));
          n.put("m", -m);
          n.put("as", "flow");
          stream(r[k], b[k], face, q[k], fluid(r[k], b[k]));
          if (rad != 0) radiates(r[k], b[k], face, rad, radiation(b[k], false, null));
        } else side(r[k], b[k], q[k], face, null);
        return;
      }
      double gap = q[0] + q[1], most = Math.max(Math.abs(q[0]), Math.abs(q[1]));
      boolean bothSolid = isSolid(r[0]) && isSolid(r[1]), bothFluid = !isSolid(r[0]) && !isSolid(r[1]);
      boolean open = open(i, r[0], r[1], b[0]);
      if (!source && !open && Math.abs(gap) > 0.02 * most && most > 1e-6) {
        notes.add(String.format(Locale.ROOT, "%s: %.4g W on one side and %.4g W on the other. The case may not be converged.", nm(i), q[0], q[1]));
      }
      if (open) {
        stream(r[0], b[0], rid(r[1]), q[0],
            fluid(r[0], b[0]).in("Q_2", "Total heat flow on the side of " + nm(r[1]), "W", HTR, null, b[1]).in("mdot_2", "Mass flow on the side of " + nm(r[1]), "kg/s", MASS, null, b[1])
                .check("-(Q_2 - mdot_2*h_0)", "From the other side of the interface", 0.02));
      } else if (source || bothFluid) {
        Map<String, Object> n = node(face, "wall", nm(i), source ? "Interface" : "Wall", celsius(val(AVG, "Temperature", b[0])));
        n.put("opt", fixed ? "Interface with a fixed temperature" : source ? "Interface with a heat source" : "Interface");
        if (inside) n.put("reg", rid(r[0]));
        if (source) {
          double[] outer = {0, 0};   // with a fixed temperature the totals do not have the external radiation
          if (fixed) for (int k = 0; k < 2; k++) if (!isSolid(r[k])) outer[k] = outerRadiation(b[k]);
          n.put("gen", outer[0] + outer[1] - gap);
          Calc c = new Calc(null, "-(Q_1 + Q_2)" + (outer[0] != 0 ? " - Q_ext1" : "") + (outer[1] != 0 ? " - Q_ext2" : ""));
          for (int k = 0; k < 2; k++) c.in("Q_" + (k + 1), "Total heat flow on the side of " + nm(r[k]), "W", HTR, null, b[k]);
          for (int k = 0; k < 2; k++) if (outer[k] != 0) c.in("Q_ext" + (k + 1), "Radiation from the outside on the side of " + nm(r[k]), "W", SUM, "ExternalBoundaryRadiationHeatFlux", b[k]);
          n.put("calc", c);
        }
        for (int k = 0; k < 2; k++) side(r[k], b[k], q[k], face, null);
      } else if (bothSolid) {
        flow(rid(r[0]), rid(r[1]), "cond", q[0], contact(b[0], b[1]));
      } else {
        int k = isSolid(r[0]) ? 1 : 0;   // the fluid side has the split
        side(r[k], b[k], q[k], rid(r[1 - k]), b[1 - k]);
      }
    }

    Calc contact(Boundary b, Boundary other) {
      Calc k = new Calc(null, "Q_tot").total(b).area(b);
      if (other != null) k.in("Q_2", "Total heat flow on the side of " + nm(other.getRegion()), "W", HTR, null, other).check("-Q_2", "From the other side of the interface", 0.02);
      return k.in("T_w", "Mean temperature of the interface", "\u00b0C", AVG, "Temperature", b).info("Q_tot/A", "Mean heat flux", "W/m\u00b2");
    }

    /** Heat leaving a region through one side of an interface, to another object. "other" is the solid side, if any. */
    void side(Region r, Boundary b, double q, String to, Boundary other) {
      if (isSolid(r)) {
        flow(rid(r), to, "cond", q, contact(b, null));
        return;
      }
      double rad = val0(SUM, "BoundaryRadiationHeatFlux", b);
      Double cond = val(SUM, "BoundaryConductionHeatFlux", b);
      flow(rid(r), to, "conv", cond == null ? q - rad : cond, inner(r, b, cond != null, other));
      if (rad != 0) radiates(r, b, to, rad, radiation(b, true, other));
      double outer = outerRadiation(b);
      if (outer != 0) {
        env(r, b, "surroundings", "Radiation", null, "Radiation to the surroundings");
        Calc k = new Calc("-int(q_ext)", "-Q_ext")
            .in("Q_ext", "Radiation from the outside to the wall", "W", SUM, "ExternalBoundaryRadiationHeatFlux", b).area(b);
        if (other != null) k.in("Q_2", "Total heat flow on the side of " + nm(other.getRegion()), "W", HTR, null, other)
            .in("Q_cond", "Heat conducted at the wall", "W", SUM, "BoundaryConductionHeatFlux", b)
            .in("Q_rad", "Net radiation at the wall", "W", SUM, "BoundaryRadiationHeatFlux", b)
            .check(val(SUM, "BoundaryRadiationHeatFlux", b) == null ? "Q_2 + Q_cond" : "Q_2 + Q_cond + Q_rad", "From the solid side, less the fluid side", 0.02);
        flow(to, bid(b) + "/surroundings", "rad", outer, k.info("-Q_ext/A", "Mean heat flux", "W/m\u00b2"));
      }
    }

    /** With a participating medium, the rest of the radiation balance is absorbed in the fluid. */
    void absorbed(Region r) {
      if (first(r) != r) return;
      String id = "radiation/" + nm(r);
      if (!byId.containsKey(id)) return;
      boolean part = false;
      for (Object m : Reflect.items(Reflect.tryCall(Reflect.tryCall(continuum(r), "getModelManager"), "getObjects"))) if (cls(m).startsWith("Participating")) part = true;
      if (!part) return;
      double net = 0;
      for (Object[] f : flows) net += f[1].equals(id) ? (Double) f[3] : f[0].equals(id) ? -(Double) f[3] : 0;
      flow(id, rid(r), "rad", net, new Calc(null, "Q_net")
          .given("Q_net", "Radiation kept by the fluid", "W", net, "Difference of the other radiation flows in " + nm(r)));
    }

    // ------------------------------------------------------------------ position in the model

    /** Limits of each region along x, y, z [m], from the face centres of its boundaries, and centre of each boundary of the map. The
     *  page draws the layout by position with them; without the limits of all regions it does not offer this layout. */
    void positions() {
      Object c = fieldFunction("Centroid");
      for (int k = 0; k < 3; k++) {
        try { extConv.put("pos/" + k, Reflect.invoke(c, "getComponentFunction", k)); } catch (Throwable t) { /* 2D: no z */ }
      }
      for (Region r : regions) {
        List<Boundary> all = new ArrayList<>(r.getBoundaryManager().getBoundaries());
        List<Double> lim = new ArrayList<>();
        for (int k = 0; k < 3; k++) for (String type : new String[] {MIN, MAX}) lim.add(evaluate(type + "|pos/" + k, type, "pos/" + k, all));
        if (lim.get(4) == null && lim.get(5) == null) { lim.set(4, 0.0); lim.set(5, 0.0); }   // 2D
        if (lim.contains(null)) {
          box.clear();
          return;
        }
        box.put(rid(r), lim);
      }
      for (Region r : regions) for (Boundary b : r.getBoundaryManager().getBoundaries()) {
        Matcher m = Pattern.compile("\\[(.*)\\]$").matcher(nm(b));
        if (isInterfaceBoundary(b) && m.find()) centre("face/" + m.group(1), b);
        if (byId.containsKey(bid(b)) || byId.containsKey(bid(b) + "/ambient") || byId.containsKey(bid(b) + "/surroundings")) centre(bid(b), b);
      }
      for (Object i : sim.getInterfaceManager().getObjects()) {
        Object b = Reflect.tryCall(i, "getBoundary0");
        if (b instanceof Boundary && byId.containsKey("interface/" + nm(i))) centre("interface/" + nm(i), (Boundary) b);
      }
    }

    void centre(String id, Boundary b) {
      if (place.containsKey(id)) return;
      List<Double> p = new ArrayList<>();
      for (int k = 0; k < 3; k++) p.add(val(AVG, "pos/" + k, b));
      if (p.get(0) == null || p.get(1) == null) return;
      if (p.get(2) == null) p.set(2, 0.0);
      place.put(id, p);
    }

    // ------------------------------------------------------------------ radiation between surfaces

    static final int MAX_SURFACES = 40;
    static final String INCOMING = "Incoming Radiation in the detailed radiation exchange of the S2S solver, Boundary 1: %s, Boundary 2: %s";

    /** Radiation between each pair of surfaces, for the surface-to-surface model. Net from 1 to 2 = radiation from 1 reaching 2, less
     *  radiation from 2 reaching 1. The sum over the pairs of a surface is its net radiation; without this agreement, or with
     *  surfaces missing, the pairs of the enclosure are left out and the page keeps one radiation object. */
    void exchanges() {
      Object solver = null;
      for (Object o : Reflect.items(Reflect.tryCall(sim.getSolverManager(), "getObjects"))) if (cls(o).equals("S2sSolver")) solver = o;
      if (solver == null || radiating.size() < 2 || Boolean.FALSE.equals(Reflect.tryCall(solver, "hasValidS2sSolution"))) return;
      if (radiating.size() > MAX_SURFACES) {
        notes.add("The radiation is shown through one box: " + radiating.size() + " surfaces radiate, and arrows between surfaces are made for up to " + MAX_SURFACES + ".");
        return;
      }
      Map<String, Map<String, Double>> in;
      try { in = exchangeTable(solver); } catch (Throwable t) {
        log.na("radiation between surfaces", t);
        notes.add("The radiation is shown through one box: the exchange between the surfaces could not be read.");
        return;
      }
      double most = 0;
      for (Object[] f : flows) most = Math.max(most, (Double) f[3]);
      Map<String, List<String>> hubs = new LinkedHashMap<>();
      for (Map.Entry<String, Object[]> e : radiating.entrySet()) hubs.computeIfAbsent((String) e.getValue()[1], x -> new ArrayList<>()).add(e.getKey());
      for (Map.Entry<String, List<String>> h : hubs.entrySet()) {
        String why = null;
        for (String a : h.getValue()) {
          Object[] f = flows.get((Integer) radiating.get(a)[0]);
          double net = f[0].equals(h.getKey()) ? -(Double) f[3] : (Double) f[3], sum = 0;
          for (String b : h.getValue()) if (!b.equals(a)) sum += incoming(in, b, a) - incoming(in, a, b);
          if (Math.abs(sum - net) > Math.max(0.02 * Math.abs(net), 0.001 * most)) {
            why = String.format(Locale.ROOT, "the exchanges of %s add up to %.4g W and its net radiation is %.4g W", a, sum, net);
          }
        }
        if (why != null) {
          notes.add(byId.get(h.getKey()).get("t") + " is shown through one box: " + why + ".");
          continue;
        }
        for (int i = 0; i < h.getValue().size(); i++) for (int j = 0; j < i; j++) {
          String a = h.getValue().get(i), b = h.getValue().get(j);
          boolean swap = incoming(in, b, a) < incoming(in, a, b);
          pair(swap ? b : a, swap ? a : b, in);
        }
      }
    }

    static double incoming(Map<String, Map<String, Double>> in, String target, String source) {
      return in.getOrDefault(target, Collections.emptyMap()).getOrDefault(source, 0.0);
    }

    void pair(String a, String b, Map<String, Map<String, Double>> in) {
      double ab = incoming(in, b, a), ba = incoming(in, a, b);
      if (ab - ba < 1e-9) return;
      Object[] x = radiating.get(a), y = radiating.get(b);
      Calc k = new Calc(null, "Q_12 - Q_21").given("Q_12", "Radiation from " + x[2] + " reaching " + y[2], "W", ab, String.format(INCOMING, b, a))
          .given("Q_21", "Radiation from " + y[2] + " reaching " + x[2], "W", ba, String.format(INCOMING, a, b));
      k.put("s", 1);
      pairs.add(new Object[] {x[0], y[0], ab - ba, k});
    }

    /** Table of Display Detailed Radiation Exchange: incoming radiation by target and source surface. STAR-CCM+ only prints it, so the
     *  messages of the server are read while it is printed. */
    @SuppressWarnings("deprecation")
    Map<String, Map<String, Double>> exchangeTable(Object solver) throws Exception {
      Set<String> names = new HashSet<>();
      for (Region r : sim.getRegionManager().getRegions()) for (Boundary b : r.getBoundaryManager().getBoundaries()) names.add(surface(b));
      StringBuffer text = new StringBuffer();
      java.util.Observer o = (from, message) -> text.append(Reflect.tryCall(message, "getString", "message"));
      Object messages = Reflect.invoke(Reflect.invoke(sim, "getServer"), "getClientNotifyHandler");
      Reflect.invoke(messages, "addObserver", "ConsoleMessage", o);
      try {
        Reflect.invoke(solver, "displayDetailedS2sExchange");
        int size = -1;
        for (int quiet = 0; quiet < 20; quiet++) {   // the messages come on another thread
          Thread.sleep(250);
          if (text.length() != size) {
            size = text.length();
            quiet = 0;
          } else if (quiet > 1) {
            Map<String, Map<String, Double>> in = parseExchange(text.toString(), names);
            if (in != null) return in;
          }
        }
      } finally {
        Reflect.invoke(messages, "removeObserver", "ConsoleMessage", o);
      }
      throw new IOException(text.length() == 0 ? "no table received" : "table incomplete or in another format");
    }

    static final Pattern EXCHANGE_ROW = Pattern.compile("(.+?)\\s+([-+0-9.eE]+)\\s+[-+0-9.eE]+\\s+[-+0-9.eE]+");

    /** One block per target surface, with a row per source surface, then Environment and Total; one table per radiation band, added
     *  up. Null when the text is not complete. */
    static Map<String, Map<String, Double>> parseExchange(String text, Set<String> names) {
      Map<String, Map<String, Double>> in = new HashMap<>();
      String at = "";
      int rows = 0, totals = 0;
      for (String line : text.split("\\R")) {
        String t = line.trim();
        if (t.startsWith("Detailed radiation exchange")) {
          if (totals != rows) return null;
          rows = totals = 0;
          continue;
        }
        if (names.contains(t) || t.endsWith("[External]") && names.contains(t.substring(0, t.length() - 10).trim())) {
          at = t;
          continue;
        }
        Matcher m = EXCHANGE_ROW.matcher(t);
        if (!m.matches()) continue;
        if (m.group(1).equals("Total")) totals++;
        else if (!m.group(1).equals("Environment")) {
          if (totals == 0) rows++;
          if (names.contains(at) && names.contains(m.group(1))) in.computeIfAbsent(at, x -> new HashMap<>()).merge(m.group(1), Double.valueOf(m.group(2)), Double::sum);
        }
      }
      return rows > 0 && totals == rows ? in : null;
    }

    // ------------------------------------------------------------------ page

    /** Writes the page in the folder of the simulation file. An existing page is kept: the new one gets a number. */
    Path write(CaseInfo c) throws IOException {
      Path tpl = Fs.inKit(HEAT_PAGE);
      String html = new String(Files.readAllBytes(tpl), StandardCharsets.UTF_8);
      int a = html.indexOf(HEAT_DATA), z = a < 0 ? -1 : html.indexOf("</script>", a);
      if (z < 0) throw new IOException("no data block in " + tpl);
      boolean unsteady = unsteadySolver() != null;
      String base = c.simBase() + "_heat_map" + (c.simBase().contains(ITER_SEP) ? "" : String.format(Locale.ROOT, ITER_SEP + "%05d", currentIteration()));
      Path dir = c.simFile.toAbsolutePath().getParent(), out = dir.resolve(base + ".html");
      for (int k = 2; Files.exists(out); k++) out = dir.resolve(base + "_" + k + ".html");
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("title", c.simBase());
      d.put("sub", (unsteady ? "Time " + Fmt.num(physicalTime()) + " s, iteration " : "Iteration ") + currentIteration() + ", " + Fmt.iso());
      d.put("file", base);
      d.put("project", c.caseDir.getFileName().toString());
      List<Object> refs = new ArrayList<>();
      for (Map.Entry<Region, Reference> x : references.entrySet()) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> in = new ArrayList<>();
        for (Region r : regions) if (!isSolid(r) && first(r) == x.getKey()) in.add(rid(r));
        m.put("r", in);
        m.put("T", x.getValue().t);
        if (Double.isNaN(tref)) m.put("from", title(x.getValue().from));
        refs.add(m);
      }
      d.put("refs", refs);
      d.put("transient", unsteady);
      d.put("notes", notes);
      d.put("nodes", nodes);
      d.put("flows", flows);
      d.put("pairs", pairs);
      if (!box.isEmpty()) {
        d.put("box", box);
        d.put("at", place);
      }
      Fs.write(out, html.substring(0, a + HEAT_DATA.length()) + json(d) + html.substring(z));
      return out;
    }

    String json(Object o) {
      StringBuilder s = new StringBuilder();
      if (o == null) return "null";
      if (o instanceof Double) return Double.isNaN((Double) o) || Double.isInfinite((Double) o) ? "null" : String.format(Locale.ROOT, "%.10g", (Double) o);
      if (o instanceof Number || o instanceof Boolean) return o.toString();
      if (o instanceof Map) {
        for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) s.append(s.length() > 0 ? "," : "").append(json(e.getKey())).append(':').append(json(e.getValue()));
        return "{" + s + "}";
      }
      if (o instanceof Object[]) o = Arrays.asList((Object[]) o);
      if (o instanceof List) {
        for (Object x : (List<?>) o) s.append(s.length() > 0 ? "," : "").append(json(x));
        return "[" + s + "]";
      }
      for (char ch : o.toString().toCharArray()) {
        if (ch == '"' || ch == '\\') s.append('\\').append(ch);
        else if (ch < 32 || ch == '<' || ch == '>' || ch == '&' || ch > 126) s.append(String.format("\\u%04x", (int) ch));
        else s.append(ch);
      }
      return "\"" + s + "\"";
    }
  }

  // =====================================================================================================
  // Calculators
  // =====================================================================================================

  /** Plays the calculator macro lib/generic/SimKitCalc.java in this session. */
  void toolCalc() {
    Path p = Fs.inKit(CALC_MACRO);
    String fallback = "Run " + p + " with File > Macro > Play Macro";
    if (!Files.isRegularFile(p)) {
      log.line("not found: " + p + "\n" + fallback);
      Ui.showText("Calculators", log.take());
      return;
    }
    try {
      log.line("running " + p);
      runMacroFile(p);
      log.line("finished SimKitCalc");
    } catch (Throwable t) {
      log.na("SimKitCalc", t);
      log.line(fallback);
      Ui.showText("Calculators", log.take());
    }
  }

  // =====================================================================================================
  // Configuration
  // =====================================================================================================

  /** Rows of config/<file> with the requested columns, read with readTable. Returns 'defaults', or an empty list,
   *  when the file is missing or unreadable. */
  List<String[]> config(String file, String[] cols, String[][] defaults) {
    Path p = Fs.config(file);
    List<String[]> out = new ArrayList<>();
    if (!Files.isRegularFile(p)) {
      log.line("  config " + file + ": not found, " + (defaults == null ? "nothing to use" : "using built-in defaults"));
      if (defaults != null) for (String[] d : defaults) out.add(Arrays.copyOf(d, cols.length));
      return out;
    }
    try {
      out.addAll(readTable(p, cols));
      log.line("  config " + file + ": " + out.size() + " row(s)");
    } catch (IOException e) {
      log.line("  config " + file + ": unreadable (" + e.getMessage() + ")" + (defaults == null ? "" : ", using defaults"));
      if (defaults != null) for (String[] d : defaults) out.add(Arrays.copyOf(d, cols.length));
    }
    return out;
  }

  /** Rows of a CSV file with the requested columns, by header name (case-insensitive) in 'cols' order. A missing
   *  column gives "". Lines whose first cell starts with '#' are comments. */
  static List<String[]> readTable(Path p, String[] cols) throws IOException {
    List<String[]> out = new ArrayList<>();
    List<String[]> rows = Csv.parse(Fs.read(p));
    if (rows.isEmpty()) return out;
    Map<String, Integer> idx = new HashMap<>();
    String[] head = rows.get(0);
    for (int i = 0; i < head.length; i++) idx.put(head[i].trim().toLowerCase(Locale.ROOT), i);
    for (int r = 1; r < rows.size(); r++) {
      String[] src = rows.get(r);
      if (src.length == 0 || src[0].trim().startsWith("#")) continue;
      String[] dst = new String[cols.length];
      for (int k = 0; k < cols.length; k++) {
        Integer i = idx.get(cols[k]);
        dst[k] = i != null && i < src.length ? src[i].trim() : "";
      }
      out.add(dst);
    }
    return out;
  }

  // =====================================================================================================
  // Batch tests
  // =====================================================================================================

  /** Batch test of a study next to the test sim. Saves R001 and R002 and prepares a submission without running bsub. */
  void testStudy() throws IOException {
    if (sessionPath().isEmpty()) throw new Cancel("the simulation has not been saved yet");
    CaseInfo c = runOrNull();
    Path base = c != null && c.caseDir.getParent() != null ? c.caseDir.getParent() : Paths.get(sessionPath()).toAbsolutePath().getParent();
    Path dir = base.resolve("STUDY_TEST_" + new SimpleDateFormat("HHmmss").format(new Date()));
    startStudy(dir, "base", "test study");
    CaseInfo r1 = requireCase();
    log.line("open run " + r1.caseId + " (" + P_RUN + " = " + findParam(P_RUN).getQuantity().getValue() + "), file " + r1.simFile.getFileName());
    try {
      GlobalParameterManager pm = sim.get(GlobalParameterManager.class);
      List<String> fold = new ArrayList<>();
      for (Object gr : pm.getGroupsManager().getObjects()) {
        List<String> in = new ArrayList<>();
        for (Object o : ((star.base.neo.ClientServerObjectManager<?>) gr).getObjects()) in.add(nm(o));
        fold.add(nm(gr) + " " + in);
      }
      log.line("parameter folders: " + fold + "; top level: " + pm.getObjects().size() + " object(s)");
    } catch (Throwable t) { log.na("parameter folders", t); }
    saveRun(dir, "finer", "test: second run");
    CaseInfo r2 = requireCase();
    log.line("open run " + r2.caseId + ", based on " + readIdentity(r2).get("based_on") + " at iteration "
        + readIdentity(r2).get("from_iteration") + "; auto-save separator "
        + sim.getSimulationIterator().getAutoSave().getSeparator());
    String[] cmd = submitCommand(r2.simFile, 4);
    log.line("submit command (not run): " + cmd[0]);
    log.line("submit script: " + writeSubmitScript(r2.simFile, cmd[0]));
    // copy as returned by the cluster, in a job folder and renamed with _iter_
    Path back = r2.simFile.getParent().resolve("job_12345_host_07").resolve(r2.simFile.getFileName().toString().replace(".sim", ITER_SEP + "00050.sim"));
    Fs.mkdirs(back.getParent());
    Files.copy(r2.simFile, back, StandardCopyOption.REPLACE_EXISTING);
    setIdentityKey(dir, dir.getFileName().toString(), "comment_v002", "**finer** mesh near the liner");
    // mesh study with coarse and medium levels, based on R002
    if (meshParams().isEmpty() || findParam(MESH_SCALE) == null) toolParametrizeMesh();
    if (!meshParams().isEmpty() && findParam(MESH_SCALE) != null) {
      double s0 = findParam(MESH_SCALE).getQuantity().getValue();
      createMeshRuns(r2, meshParams(), new ArrayList<>(Arrays.asList(new MeshLevel("coarse", 2.0 * s0), new MeshLevel("medium", s0, true))), true);
    }
    for (String[] r : trackerRows(dir)) {
      log.line(String.format("study row %s  file %-40s based on %-8s comment %s", runId(runOf(r[COL_ID])), r[COL_FILE],
          r[COL_BASED].isEmpty() ? "-" : runOf(r[COL_BASED]) > 0 ? runId(runOf(r[COL_BASED])) : r[COL_BASED], r[COL_COMMENT].replace("\n", " | ")));
    }
    log.line("study row label of the returned file: " + fileLabel(back.getFileName().toString()));
    // Save as new run > "Root of a new study instead" makes the open run R001 of a new study
    CaseInfo before = requireCase();
    Path dir2 = dir.resolveSibling(dir.getFileName() + "_branch");
    startStudy(dir2, "branch", "test: new study from " + before.caseId);
    log.line("new study from a run: " + requireCase().caseId + " based on " + readIdentity(requireCase()).get("based_on"));
  }

  /** Batch test of Open in STAR-CCM+ in the tracker. The open file is reported as already open. Another run of the
   *  project is loaded, reported and closed again. */
  void testOpenSim() {
    CaseInfo c = requireCase();
    log.line("open sim: " + c.simFile.getFileName() + " -> " + (openSim(c.simFile) == null ? "already open (not loaded twice)" : "LOADED AGAIN"));
    try {
      loadDialog(c.simFile, false);
      log.line("open sim: STAR-CCM+ Load dialog found (OpenOptionsDialog, setSimFile, show)");
    } catch (Throwable t) {
      log.line("open sim: STAR-CCM+ Load dialog NOT found (" + reason(t) + "): the tracker loads with default options");
    }
    for (String[] r : trackerRows(c.caseDir)) {
      Path f = fileOf(c.caseDir, r);
      if (Fs.same(f, c.simFile)) continue;
      Simulation s = openSim(f);
      log.line("open sim: " + f.getFileName() + " -> " + (s == null ? "already open" : "loaded as '" + s.getPresentationName()
          + "', simulations open: " + SimulationManager.getSingleton().simulations().size()));
      if (s != null) s.close(star.base.neo.ServerConnection.CloseOption.Close);
      log.line("open sim: closed again, simulations open: " + SimulationManager.getSingleton().simulations().size());
      return;
    }
    log.line("open sim: no other run in " + c.caseDir + " to open");
  }

  /** Batch test of the naming tools on a conjugate heat transfer layout, in memory (the sim is not saved). The layout
   *  has a solid region with boundary IF_plate, an interface whose fluid boundary is renamed IF_face5, and a fluid wall
   *  renamed IN_face2 to give prefix and type mismatches. */
  void testCht() {
    Region fluid = null;
    for (Region r : sim.getRegionManager().getRegions()) if (fluid == null) fluid = r;
    Boundary f5 = null, f2 = null;
    for (Boundary b : fluid.getBoundaryManager().getBoundaries()) {
      if (nm(b).endsWith("WALL_face5")) f5 = b;
      if (nm(b).endsWith("WALL_face2")) f2 = b;
    }
    f5.setPresentationName("IF_face5");
    f2.setPresentationName("IN_face2");
    Region solid = sim.getRegionManager().createEmptyRegion();
    solid.setPresentationName("S_plate");
    try {   // the region type follows the solid continuum
      PhysicsContinuum sc = sim.getContinuumManager().createContinuum(PhysicsContinuum.class);
      sc.setPresentationName("PH_SOLID");
      for (String m : new String[] {"star.metrics.ThreeDimensionalModel", "star.common.ImplicitUnsteadyModel", "star.material.SolidModel",
          "star.segregatedenergy.SegregatedSolidEnergyModel"}) {
        try { sc.enable((Class) Class.forName(m)); } catch (Throwable t) { log.na("solid model " + m, t); }
      }
      solid.setPhysicsContinuum(sc);
    } catch (Throwable t) { log.na("solid continuum", t); }
    log.line("cht: region type of S_plate: " + cls(solid.getRegionType()));
    Boundary plate = solid.getBoundaryManager().createEmptyBoundary("IF_plate");
    Boundary lone = solid.getBoundaryManager().createEmptyBoundary("IF_lone");
    try {
      sim.getInterfaceManager().createDirectInterface(f5, plate, "IF_test");
      log.line("cht: interface created");
    } catch (Throwable t) { log.na("cht: interface", t); }
    for (Region r : new Region[] {fluid, solid}) {
      for (Boundary b : r.getBoundaryManager().getBoundaries()) log.line("cht: boundary " + nm(r) + " / " + nm(b) + ": " + cls(b) + ", type "
          + cls(b.getBoundaryType()) + (isInterfaceBoundary(b) ? " (interface boundary: left out)" : ""));
    }
    for (Boundary b : new Boundary[] {f5, plate, lone, f2}) {
      log.line("cht: " + nm(b.getRegion()) + " / " + nm(b) + ": type " + cls(b.getBoundaryType()) + ", interfaces " + (inInterface(b) ? "yes" : "no")
          + ", solid region " + isSolid(b.getRegion()));
    }
    logNames();
    for (NameRow x : nameRows()) {
      if (!x.token.isEmpty()) {
        log.line("cht: Set type on " + x.path + " (" + x.token + "_), proposal '" + x.proposed + "'");
        try {
          ((Boundary) x.o).setBoundaryType((Class) Class.forName("star.common.MassFlowBoundary"));
          log.line("cht: now " + cls(((Boundary) x.o).getBoundaryType()));
        } catch (Throwable t) { log.na("cht: set type", t); }
      }
    }
    for (Map.Entry<String, List<Boundary>> e : boundariesByToken().entrySet()) {
      List<String> n = new ArrayList<>();
      for (Boundary b : e.getValue()) n.add(nm(b.getRegion()) + "/" + nm(b));
      log.line("cht: default surfaces " + e.getKey() + ": " + n);
    }
    for (String[] k : preSubmitChecks()) log.line("cht: pre-submit " + k[0] + "  " + k[1]);
    List<String> ifs = new ArrayList<>();
    for (SelTarget x : selTargets()) if (x.kind.equals("interface")) ifs.add(x.name + " (" + x.region + ")");
    log.line("cht: interface objects for reports: " + ifs);
    try {   // an interface boundary as an object of a report
      Object ib = null;
      for (SelTarget x : selTargets()) if (x.kind.equals("interface") && ib == null) ib = x.o;
      if (ib != null) {
        MaxReport mr = sim.getReportManager().createReport(MaxReport.class);
        mr.setFieldFunction((FieldFunction) objField("Temperature"));
        log.line("cht: report on interface -> " + applyObjects(Collections.singletonList(mr), Collections.singleton(ib),
            Collections.emptySet(), Collections.singletonList(ib)) + " objects " + namesList(partsOf(mr)));
      }
    } catch (Throwable t) { log.na("cht: report on interface", t); }
    testDivergence();
    log.line("cht: done (the simulation is not saved)");
  }

  /** Batch test of 3D-CAD face naming, in memory (the sim is not saved). Builds three blocks named like burner parts,
   *  names two faces by hand, runs Name from body, Set rest name and Unite with Transfer face names, then makes a
   *  geometry part from the united body. */
  void testCad() {
    star.cadmodeler.SolidModelManager smm = sim.get(star.cadmodeler.SolidModelManager.class);
    final star.cadmodeler.CadModel m = smm.createSolidModel();
    m.setPresentationName("CAD_test");
    log.line("cad: model created, editing " + smm.isEditing());
    star.common.Units u = (star.common.Units) sim.getUnitsManager().getObject("m");
    String[] names = {"draft tube", "stator", "electrode.1"};
    List<star.cadmodeler.Body> bodies = new ArrayList<>();
    for (int i = 0; i < names.length; i++) {
      star.cadmodeler.BlockPrimitiveFeature f = m.getFeatureManager().createBlockPrimitiveFeature();
      f.setCoordinateSystem(sim.getCoordinateSystemManager().getLabCoordinateSystem());
      f.getCenter().setCoordinate(u, u, u, new star.base.neo.DoubleVector(new double[] {0.1 * i, 0, 0}));
      for (star.cadmodeler.CadModelScalarQuantity q : new star.cadmodeler.CadModelScalarQuantity[] {f.getLength(), f.getWidth(), f.getHeight()}) {
        q.setUnits(u);
        q.setValue(0.1);
      }
      m.getFeatureManager().execute(f);
      star.cadmodeler.Body b = f.getBody();
      b.setPresentationName(names[i]);
      bodies.add(b);
    }
    log.line("cad: bodies " + bodies.size() + ", faces of the first " + bodies.get(0).getFaceManager().getFaces().size());
    try {
      star.cadmodeler.Face f0 = bodies.get(1).getFaceManager().getFaces().iterator().next();
      m.setFaceNameAttributes(Collections.singletonList(f0), "IN_fuel");
      star.cadmodeler.Face f1 = bodies.get(0).getFaceManager().getFaces().iterator().next();
      m.setFaceNameAttributes(Collections.singletonList(f1), "swirl");
      log.line("cad: faces named by hand: IN_fuel (stator), swirl (draft tube); assigned name read back '" + f0.getAssignedName()
          + "', presentation '" + f0.getPresentationName() + "'");
    } catch (Throwable t) { log.na("cad: names by hand", t); }
    logCad();
    List<NameRow> rows = new ArrayList<>();
    Map<String, Set<String>> taken = new HashMap<>();
    cadNameRows(rows, taken);
    for (NameRow x : rows) if (x.problem && !x.proposed.isEmpty()) log.line("cad: apply " + x.path + " -> " + x.proposed + ": " + cadApply(x, x.proposed));
    for (NameRow x : rows) if (x.name.equals("swirl")) log.line("cad: rename swirl -> " + cadName("WALL", "swirl") + ": " + cadApply(x, cadName("WALL", "swirl")));
    List<NameRow> clash = new ArrayList<>();
    cadNameRows(clash, taken = new HashMap<>());
    for (NameRow x : clash) if (x.base.equals("stator")) x.proposed = "IN_fuel";
    nameClashes(clash, taken);
    for (NameRow x : clash) if (x.base.equals("stator")) log.line("cad: default name IN_fuel on stator (also a face name there): [" + x.issue + "]");
    logCad();
    try {
      star.cadmodeler.UniteBodiesFeature uf = m.getFeatureManager().createUniteBodies2(bodies);
      log.line("cad: unite, Transfer face names by default: " + uf.isTransferFaceNames());
      uf.setTransferFaceNames(true);
      m.getFeatureManager().execute(uf);
      log.line("cad: united");
      logCad();
      uf.setTransferFaceNames(false);
      for (String w : cadWarnings()) log.line("cad: with Transfer face names off: " + w);
      uf.setTransferFaceNames(true);
    } catch (Throwable t) { log.na("cad: unite", t); }
    try {
      smm.endEditCadModel(m);
      m.createParts(new ArrayList<>(m.getBodyManager().getBodies()));
      for (Object p : sim.get(SimulationPartManager.class).getParts()) {
        if (!(p instanceof star.cadmodeler.SolidModelPart)) continue;
        List<String> ps = new ArrayList<>();
        Object s = Reflect.tryCall(p, "getPartSurfaces");
        if (s instanceof Collection) for (Object o : (Collection<?>) s) ps.add(nm(o));
        log.line("cad: part " + nm(p) + " surfaces " + ps);
      }
      log.line("cad: parts note:" + cadPartsNote());
    } catch (Throwable t) { log.na("cad: parts", t); }
    log.line("cad: done (the simulation is not saved)");
  }

  /** Batch test of Reports per object, in memory (the sim is not saved). Plans and creates T and p reports (maximum,
   *  area average, volume average) on the WALL_ boundaries and the first region and checks that a second run creates
   *  nothing. Also covers a report over all walls, the rename of a hand-made report used in an expression, and a name
   *  with '-' in ${...}. */
  void testObjReports() {
    loadPrefixes();
    ObjNames n = objNames();
    List<ObjQty> qs = objQuantities(n);
    List<ObjTarget> objs = objTargets();
    List<String> ql = new ArrayList<>();
    for (ObjQty q : qs) ql.add(q.label + "=" + q.code + " (" + q.ffName + ")");
    log.line("obj: pattern " + n.pattern + "; quantities " + ql);
    List<String> ol = new ArrayList<>();
    for (ObjTarget x : objs) ol.add(x.name + "[" + x.kind + "]");
    log.line("obj: objects " + ol);
    log.line("obj: other scalar fields " + objOtherFields(qs).size());
    for (ObjQty q : qs) q.pick = q.key.equals("Temperature") || q.key.equals("Pressure");
    boolean firstRegion = true;
    ObjTarget wall = null, other = null;
    for (ObjTarget x : objs) {
      if (x.kind.equals("WALL")) { x.pick = true; if (wall == null) wall = x; }
      else if (x.region() && firstRegion) { x.pick = true; firstRegion = false; }
      else if (!x.region() && other == null) other = x;
    }
    List<String> stats = Arrays.asList("maximum", "area average", "volume average");
    ObjState st = objState(n, qs, objs);
    List<ObjRow> plan = objPlan(n, qs, stats, objs, false, "", "quantity", st);
    int na = 0;
    for (ObjRow r : plan) {
      if (r.action.equals("n/a")) { na++; continue; }
      log.line("obj: plan " + r.action + " " + r.name + (r.note.isEmpty() ? "" : " (" + r.note + ")") + (r.plotTitle == null ? "" : " plot " + r.plotTitle));
    }
    log.line("obj: plan " + plan.size() + " rows, " + na + " n/a");
    log.line("obj: apply -> " + objApply(plan, "quantity"));
    int again = 0;
    for (ObjRow r : objPlan(n, qs, stats, objs, false, "", "quantity", objState(n, qs, objs))) if (r.action.equals("create")) again++;
    log.line("obj: the same plan again: " + again + " to create (expected 0)");
    for (ObjSet x : objSets(n, qs, objs)) log.line("obj: set " + x.label + " " + x.have + "/" + x.total);
    List<ObjRow> comb = objPlan(n, qs, Collections.singletonList("maximum"), objs.stream().filter(x -> x.kind.equals("WALL")).collect(java.util.stream.Collectors.toList()),
        true, "walls", "object", objState(n, qs, objs));
    for (ObjRow r : comb) log.line("obj: combined " + r.action + " " + r.name + " on " + r.parts.size() + " object(s)" + (r.note.isEmpty() ? "" : " (" + r.note + ")"));
    log.line("obj: apply combined -> " + objApply(comb, "object"));
    try {
      ObjTarget t = other != null ? other : wall;
      MinReport hand = sim.getReportManager().createReport(MinReport.class);
      hand.setFieldFunction((FieldFunction) objField("Pressure"));
      hand.getParts().setObjects((NamedObject) t.o);
      String handName = nm(hand);
      hand.createMonitor();
      ExpressionReport ex = sim.getReportManager().createReport(ExpressionReport.class);
      ex.setPresentationName("x_obj_expr");
      ex.setDefinition("${" + handName + "} * 2");
      log.line("obj: report by hand '" + handName + "' (minimum of Pressure on " + t.name + "), expression " + ex.getDefinition());
      ObjState s2 = objState(n, qs, objs);
      for (ObjRow r : s2.renames) {
        log.line("obj: rename proposed " + r.note + " -> " + r.name);
        r.pick = true;
      }
      log.line("obj: apply renames -> " + objApply(s2.renames, "none"));
      List<String> mons = new ArrayList<>();
      for (Object m : sim.getMonitorManager().getObjects()) if (nm(m).contains("_min_")) mons.add(nm(m));
      log.line("obj: after rename: expression " + ex.getDefinition() + "; monitors " + mons);
      ExpressionReport dash = sim.getReportManager().createReport(ExpressionReport.class);
      dash.setPresentationName("r_test_dash-name");
      dash.setDefinition("3");
      ExpressionReport ed = sim.getReportManager().createReport(ExpressionReport.class);
      ed.setPresentationName("x_obj_dash");
      ed.setDefinition("${r_test_dash-name} + 0");
      String v1, v2;
      try { v1 = String.valueOf(dash.getReportMonitorValue()); } catch (Throwable e) { v1 = "n/a (" + reason(e) + ")"; }
      try { v2 = String.valueOf(ed.getReportMonitorValue()); } catch (Throwable e) { v2 = "n/a (" + reason(e) + ")"; }
      log.line("obj: name with '-' in ${...}: report " + v1 + ", expression ${r_test_dash-name} + 0 = " + v2 + " (expected 3)");
    } catch (Throwable t) { log.na("obj: rename test", t); }
    List<String> folders = new ArrayList<>();
    for (Object m : new Object[] {sim.getReportManager(), sim.getMonitorManager(), sim.getPlotManager()}) {
      try {
        for (Object g : ((star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(m, "getGroupsManager")).getObjects()) folders.add(nm(m) + "/" + nm(g));
      } catch (Throwable t) { /* no folders */ }
    }
    List<String> pl = new ArrayList<>();
    for (Object p : sim.getPlotManager().getObjects()) if (p instanceof MonitorPlot) pl.add(nm(p));
    log.line("obj: folders " + folders + "; plots " + pl);
    try {
      ReportsData rd = reportsData(n, qs, objs);
      int pres = 0, add = 0, upd = 0, no = 0;
      for (StdReport x : rd.std) { if (x.present) pres++; else if (x.why != null) no++; else if (x.existing != null) upd++; else add++; }
      log.line("obj: Reports window: " + rd.reports + " reports, " + rd.monitors + " monitors, " + rd.plots + " plots; Standard: " + pres
          + " present, " + add + " add, " + upd + " update, " + no + " not possible; In this simulation: " + rd.inv.size() + " rows");
      int k = 0;
      for (InvRow x : rd.inv) {
        if (k++ < 6 || x.rename != null) log.line("obj:   " + x.name + " | " + x.type + " | " + x.field + " | " + x.on + " | " + x.folder
            + (x.rename == null ? "" : " | rename to " + x.rename.name));
      }
    } catch (Throwable t) { log.na("obj: Reports window data", t); }
    testManage();
    testDivergence();
    log.line("obj: done (the simulation is not saved)");
  }

  /** Batch test of the Divergence set: create the reports that fit, read the location of one, remove the set. */
  void testDivergence() {
    try {
      for (Cont k : continua()) log.line("div: continuum " + k.name + " (" + k.summary().replace("·", "/") + "), regions " + namesList(k.regions));
      List<StdReport> all = stdPlan();
      int n = 0;
      for (StdReport x : all) {
        if (!x.def[1].equals("divergence")) continue;
        log.line("div: " + x.def[0] + " | on " + x.on + " | " + (x.why == null ? "can be made" : x.why) + " | makes " + x.names()
            + " | regions " + namesList(x.target));
        if (x.why == null) { x.on = true; n++; }
        else x.on = false;
      }
      for (StdReport x : all) if (!x.def[1].equals("divergence")) x.on = false;
      log.line("div: create " + n + " -> " + stdApply(all));
      for (Object r : setReports("divergence")) {
        Object ffs = Reflect.tryCall(r, "getCollocatedFieldFunctions");
        List<String> names = new ArrayList<>();
        if (ffs instanceof Collection) for (Object f : (Collection<?>) ffs) names.add(ffName(f));
        String v = "";
        try {
          Object val = Reflect.invoke(r, "getReportMonitorValue");
          v = " value " + val;
          if (ffs instanceof List && !((List<?>) ffs).isEmpty()) {
            v += " at (" + Reflect.invoke(r, "getCollocatedValue", ((List<?>) ffs).get(0)) + ", " + Reflect.invoke(r, "getCollocatedValue", ((List<?>) ffs).get(1))
                + ", " + Reflect.invoke(r, "getCollocatedValue", ((List<?>) ffs).get(2)) + ")";
          }
        } catch (Throwable t) { v = " value n/a (" + reason(t) + ")"; }
        log.line("div:   " + nm(r) + " collocated " + names + v);
      }
      for (Object p : sim.getPlotManager().getObjects()) {
        if (!nm(p).startsWith("Divergence")) continue;
        List<String> ax = new ArrayList<>();
        try { for (Object a : (Collection<?>) Reflect.invoke(Reflect.invoke(p, "getAxisManager"), "getAxes")) ax.add(nm(a) + " log " + Reflect.tryCall(a, "getLogarithmic")); }
        catch (Throwable t) { ax.add("axes n/a"); }
        log.line("div: plot " + nm(p) + " curves " + ((MonitorPlot) p).getObjects().size() + " axes " + ax);
      }
      try {
        star.base.neo.ClientServerObjectGroupManager rg = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(sim.getReportManager(), "getGroupsManager");
        star.base.neo.ClientServerObjectGroupManager pg = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(sim.getPlotManager(), "getGroupsManager");
        List<Object> rs = setReports("divergence");
        log.line("div: folder of " + nm(rs.get(0)) + ": " + folderPath(rg, rs.get(0)));
        for (Object p : sim.getPlotManager().getObjects()) if (nm(p).startsWith("Divergence")) log.line("div: folder of plot " + nm(p) + ": " + folderPath(pg, p));
      } catch (Throwable t) { log.na("div: folders", t); }
      for (String g : new String[] {"massBalance", "temperature"}) {
        List<StdReport> one = stdPlan();
        for (StdReport x : one) x.on = x.def[1].equals(g) && x.why == null;
        log.line("del: create " + g + " -> " + stdApply(one) + " " + namesList(setReports(g)));
        log.line("del: delete group " + g + " -> " + removeSet(g, null) + " left " + namesList(setReports(g)));
      }
      try {   // Existing: all reports of a folder in one delete, then the empty folders
        List<StdReport> one = stdPlan();
        for (StdReport x : one) x.on = x.def[1].equals("massBalance") && x.why == null;
        stdApply(one);
        star.base.neo.ClientServerObjectGroupManager rg = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(sim.getReportManager(), "getGroupsManager");
        List<Object> in = new ArrayList<>();
        for (Object r : sim.getReportManager().getObjects()) if (folderPath(rg, r).startsWith("Predefined/Mass balance")) in.add(r);
        log.line("del: folder Predefined/Mass balance " + namesList(in) + " -> " + deleteReports(in) + pruneFolder(sim.getReportManager(), "Predefined/Mass balance"));
        List<String> left = new ArrayList<>();
        for (Object r : sim.getReportManager().getObjects()) if (nm(r).startsWith("r_mdot")) left.add(nm(r) + " in " + folderPath(rg, r));
        List<String> sub = new ArrayList<>();
        for (Object g0 : rg.getObjects()) if ("Predefined".equals(nm(g0))) for (Object g2 : ((star.base.neo.ClientServerObjectGroup) g0).getGroupsManager().getObjects()) sub.add(nm(g2));
        log.line("del: after folder delete " + left + ", Predefined sub-folders " + sub);
      } catch (Throwable t) { log.na("del: folder delete", t); }
      try {   // full cycle: create all, delete all reports, delete all plots, create all again
        List<StdReport> one = stdPlan();
        for (StdReport x : one) x.on = x.why == null;
        log.line("cyc: create -> " + stdApply(one));
        log.line("cyc: delete reports -> " + deleteReports(new ArrayList<Object>(sim.getReportManager().getObjects())));
        List<Object> pl = new ArrayList<>();
        for (Object p : sim.getPlotManager().getObjects()) if (p instanceof MonitorPlot && !"ResidualPlot".equals(cls(p))) pl.add(p);
        log.line("cyc: delete plots -> " + deletePlots(pl));
        List<String> mons = new ArrayList<>();
        for (Object m : sim.getMonitorManager().getObjects()) if (m instanceof ReportMonitor) mons.add(nm(m));
        log.line("cyc: left " + sim.getReportManager().getObjects().size() + " reports, report monitors " + mons + ", " + sim.getPlotManager().getObjects().size() + " plots");
        one = stdPlan();
        for (StdReport x : one) x.on = x.why == null;
        log.line("cyc: create again -> " + stdApply(one));
        log.line("cyc: delete reports only -> " + deleteReports(new ArrayList<Object>(sim.getReportManager().getObjects())));
        List<String> left = new ArrayList<>();
        for (Object p : sim.getPlotManager().getObjects()) left.add(nm(p));
        log.line("cyc: plots left " + left);
        List<String> fl = new ArrayList<>();
        for (Object m : new Object[] {sim.getReportManager(), sim.getMonitorManager(), sim.getPlotManager()}) {
          star.base.neo.ClientServerObjectGroupManager gm = (star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(m, "getGroupsManager");
          for (Object g : gm.getObjects()) fl.add(nm(m) + ":" + nm(g));
        }
        log.line("cyc: folders left " + fl);
        one = stdPlan();
        for (StdReport x : one) x.on = x.why == null;
        log.line("cyc: create after reports only -> " + stdApply(one));
      } catch (Throwable t) { log.na("cyc: full cycle", t); }
      log.line("div: sets " + debugSets());
      log.line("div: delete row r_div_T_max -> " + removeSet("divergence", "r_div_T_max") + " left " + namesList(rowReports("r_div_T_max")));
      log.line("div: remove -> " + removeSet("divergence", null));
      int left = setReports("divergence").size(), plots = 0;
      for (Object p : sim.getPlotManager().getObjects()) if (nm(p).equals(plotName("divergence"))) plots++;
      log.line("div: after remove " + left + " reports, " + plots + " plots");
      List<String> top = new ArrayList<>();
      for (Object m : new Object[] {sim.getReportManager(), sim.getPlotManager()}) {
        for (Object g : ((star.base.neo.ClientServerObjectGroupManager) Reflect.invoke(m, "getGroupsManager")).getObjects()) {
          top.add(nm(m) + ":" + nm(g) + (g instanceof star.base.neo.ClientServerObjectGroup ? "[" + namesList(new ArrayList<>(((star.base.neo.ClientServerObjectGroup) g).getGroupsManager().getObjects())) + "]" : ""));
        }
      }
      log.line("div: folders after remove " + top);
    } catch (Throwable t) { log.na("div: divergence set", t); }
  }

  /** Batch test of the In this simulation page actions: objects of a report (remove one, add a plane section and an
   *  interface boundary, Undo), curves of a plot (reverse, Undo) and Plot selected. In memory, not saved. */
  void testManage() {
    try {
      ReportsData d = new ReportsData();
      d.inv = inventory(new ObjState());
      manageData(d);
      Map<String, Integer> kinds = new TreeMap<>();
      for (SelTarget x : d.targets) kinds.merge(x.group, 1, Integer::sum);
      log.line("mgr: " + d.reps.size() + " reports, " + d.plotList.size() + " plots, objects by group " + kinds);
      RepInfo two = null;
      for (RepInfo x : d.reps) if (!x.formula && !x.query && x.parts.size() >= 2 && two == null) two = x;
      if (two == null) { log.line("mgr: no report with 2 objects"); return; }
      Object plane = null;
      try {
        plane = sim.getPartManager().createImplicitPart(new NeoObjectVector(sim.getRegionManager().getRegions().toArray()),
            new star.base.neo.DoubleVector(new double[] {0, 0, 1}), new star.base.neo.DoubleVector(new double[] {0, 0, 0}));
        ((NamedObject) plane).setPresentationName("x_mgr_plane");
      } catch (Throwable t) { log.na("mgr: plane section", t); }
      Object iface = null;
      for (SelTarget x : selTargets()) if (x.kind.equals("interface") && iface == null) iface = x.o;
      Set<Object> rem = Collections.newSetFromMap(new IdentityHashMap<>()), add = Collections.newSetFromMap(new IdentityHashMap<>());
      rem.add(two.parts.get(0));
      if (plane != null) add.add(plane);
      if (iface != null) add.add(iface);
      List<Object> order = new ArrayList<>(add);
      log.line("mgr: " + two.name + " before: " + namesList(two.parts));
      log.line("mgr: apply -> " + applyObjects(Collections.singletonList(two.report), add, rem, order));
      log.line("mgr: " + two.name + " after: " + namesList(partsOf(two.report)));
      lastUndo.run();
      log.line("mgr: after undo: " + namesList(partsOf(two.report)));
      Set<Object> allParts = Collections.newSetFromMap(new IdentityHashMap<>());
      allParts.addAll(partsOf(two.report));
      log.line("mgr: remove all -> " + applyObjects(Collections.singletonList(two.report), Collections.emptySet(), allParts, new ArrayList<>()));
      log.line("mgr: after remove all: " + namesList(partsOf(two.report)));
      lastUndo.run();
      PlotInfo pl = null;
      for (PlotInfo x : d.plotList) if (x.monitors.size() >= 2 && pl == null) pl = x;
      if (pl != null) {
        List<Object> less = new ArrayList<>(pl.monitors);
        less.remove(less.size() - 1);
        log.line("mgr: plot " + pl.name + " curves " + namesList(pl.monitors) + "; last removed -> " + applyCurves(pl.plot, less));
        log.line("mgr: plot now " + namesList(new ArrayList<Object>(((MonitorPlot) pl.plot).getObjects())));
        lastUndo.run();
        log.line("mgr: plot after undo " + namesList(new ArrayList<Object>(((MonitorPlot) pl.plot).getObjects())));
      }
      List<Object> reps = new ArrayList<>();
      for (RepInfo x : d.reps) if (!x.formula && reps.size() < 3) reps.add(x.report);
      log.line("mgr: plot selected (one plot x_mgr_plot) -> " + plotSelected(reps, "one", "x_mgr_plot", null));
      log.line("mgr: plot selected (per quantity) -> " + plotSelected(reps, "quantity", "", null));
      log.line("mgr: plot selected (per object) -> " + plotSelected(reps, "object", "", null));
      ReportsData d2 = new ReportsData();
      d2.inv = inventory(new ObjState());
      manageData(d2);
      RepInfo free = null, used = null;
      for (RepInfo x : d2.reps) {
        if (!x.usedBy.isEmpty() && used == null) used = x;
        if (x.usedBy.isEmpty() && x.monitor != null && !x.plots.isEmpty() && free == null) free = x;
      }
      if (used != null) {
        log.line("mgr: " + used.name + " used by " + used.usedBy + " (kept by Delete)");
        log.line("mgr: rename -> " + renameObject(used.report, used.name + "_x"));
        for (Object r : sim.getReportManager().getObjects()) {
          Object def = Reflect.tryCall(r, "getDefinition");
          if (def instanceof String && ((String) def).contains(used.name)) log.line("mgr:   " + nm(r) + " = " + def);
        }
        lastUndo.run();
        log.line("mgr: after undo: " + nm(used.report));
      }
      if (free != null) {
        String mon = nm(free.monitor);
        log.line("mgr: delete " + free.name + " (monitor " + mon + ", plots " + free.plots + ", criteria " + free.criteria + ") -> "
            + deleteReports(Collections.singletonList(free.report)));
        boolean monLeft = false;
        for (Object m : sim.getMonitorManager().getObjects()) monLeft |= nm(m).equals(mon);
        boolean repLeft = false;
        for (Object r : sim.getReportManager().getObjects()) repLeft |= nm(r).equals(free.name);
        log.line("mgr: after delete: report left " + repLeft + ", monitor left " + monLeft);
      }
      for (PlotInfo x : d2.plotList) {
        if (!x.name.equals("x_mgr_plot")) continue;
        log.line("mgr: delete plot x_mgr_plot -> " + deletePlots(Collections.singletonList(x.plot)));
        boolean left = false;
        for (Object p : sim.getPlotManager().getObjects()) left |= nm(p).equals("x_mgr_plot");
        log.line("mgr: after delete: plot left " + left);
      }
      int empty = 0;
      for (RepInfo x : d2.reps) if (x.empty()) empty++;
      log.line("mgr: reports with no objects: " + empty);
    } catch (Throwable t) { log.na("mgr: test", t); }
  }

  // =====================================================================================================
  // Helpers
  // =====================================================================================================

  static String nm(Object o) {
    try { return ((ClientServerObject) o).getPresentationName(); } catch (Throwable t) { return String.valueOf(o); }
  }

  static String cls(Object o) { return o == null ? "none" : o.getClass().getSimpleName(); }

  /** Plays another macro file inside this session. */
  void runMacroFile(Path p) {
    new StarScript(getActiveRootObject(), new java.io.File(p.toString())).play();
  }

  static String reason(Throwable t) {
    String m = t.getMessage();
    return t.getClass().getSimpleName() + (m == null ? "" : ": " + Fmt.cut(m.split("\\r?\\n")[0], 160));
  }

  /** Thrown to stop a tool quietly (user cancelled, or a precondition is not met). */
  static final class Cancel extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Cancel(String msg) { super(msg); }
  }

  /** Output-window logger that also keeps the text of the running tool for the result dialog. */
  static final class Log {
    final Simulation sim;
    final StringBuilder buf = new StringBuilder();

    Log(Simulation sim) { this.sim = sim; }

    /** True in the thread of the background name count, which must not write into the log of a running tool. */
    final ThreadLocal<Boolean> mute = ThreadLocal.withInitial(() -> Boolean.FALSE);

    void line(String s) {
      if (mute.get()) return;
      buf.append(s).append('\n');
      try { sim.println("[SimKit] " + s); } catch (Throwable t) { System.out.println("[SimKit] " + s); }
    }

    void na(String what, Throwable t) { line("  " + what + ": n/a (" + reason(t) + ")"); }

    String take() {
      String s = buf.toString();
      buf.setLength(0);
      return s;
    }
  }

  /** Environment: headless detection, batch action, user name. */
  static final class Env {
    static String action() {
      String a = System.getProperty("simkit.action");
      if (a == null || a.trim().isEmpty()) a = System.getenv("SIMKIT_ACTION");
      return a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
    }

    /** Reason for batch mode, or null for the GUI. Batch if an action is given, Java is headless, the process was started
     *  with "-batch", or no window of this JVM is visible (a macro played in the GUI client sees its main window).
     *  Env SIMKIT_GUI=1 forces the menu. */
    static String headlessReason() {
      if (!action().isEmpty()) return "simkit.action / SIMKIT_ACTION is set";
      if ("1".equals(System.getenv("SIMKIT_GUI"))) return null;
      try { if (GraphicsEnvironment.isHeadless()) return "Java is headless"; } catch (Throwable t) { return "no display"; }
      try {
        String cmd = java.lang.ProcessHandle.current().info().commandLine().orElse("");
        if (Pattern.compile("\\s-batch(\\s|$)").matcher(cmd).find()) return "process started with -batch";
      } catch (Throwable t) { /* unknown */ }
      try {
        for (java.awt.Frame f : java.awt.Frame.getFrames()) if (f.isVisible()) return null;
        return "no visible window in this JVM (set env SIMKIT_GUI=1 to force the menu)";
      } catch (Throwable t) {
        return null;
      }
    }

    static String user() { return System.getProperty("user.name", "unknown"); }

    /** Tool requested by a toolbar button macro through the system property simkit.tool, cleared once read. Null: menu. */
    static Tool directTool() {
      String t = System.getProperty("simkit.tool");
      if (t == null || t.trim().isEmpty()) return null;
      System.clearProperty("simkit.tool");
      return Tool.of(t);
    }

    /** Marks a window as a SimKit window and applies the preference to it. */
    static void track(java.awt.Window w) {
      if (w instanceof javax.swing.RootPaneContainer) ((javax.swing.RootPaneContainer) w).getRootPane().putClientProperty("simkit.window", Boolean.TRUE);
      try { w.setAlwaysOnTop(false); } catch (Throwable t) { /* not supported by this window system */ }   // stays above STAR-CCM+ through its owner only
    }

    /** Per-user remembered value, e.g. the last project folder; null if not available. */
    static String pref(String key) {
      try { return java.util.prefs.Preferences.userRoot().node("simkit").get(key, null); } catch (Throwable t) { return null; }
    }

    static void setPref(String key, String value) {
      try { java.util.prefs.Preferences.userRoot().node("simkit").put(key, value); } catch (Throwable t) { /* not kept */ }
    }
  }

  /** File system: kit location, write guard, small read/write helpers. */
  static final class Fs {
    static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    /** SimKit root, the folder of SimKit.java, set in execute() from resolvePath. All kit files are reached through
     *  inKit("<relative/path>"). */
    static Path ROOT;

    static Path kit() { return ROOT; }

    /** A file or folder of the kit, relative to the root with '/' (same text on Windows and Linux). */
    static Path inKit(String rel) {
      Path p = kit();
      for (String part : rel.split("/")) if (!part.isEmpty()) p = p.resolve(part);
      return p;
    }

    static Path config(String file) { return inKit(CONFIG_DIR + "/" + file); }

    /** Folders SimKit may write in: the project folders it handles in this session. */
    static final List<Path> ALLOWED = new ArrayList<>();

    static void allow(Path dir) {
      Path d = dir.toAbsolutePath().normalize();
      for (Path a : ALLOWED) if (same(a, d)) return;
      ALLOWED.add(d);
    }

    /** Comparison key of a path: case-insensitive on Windows only (Linux file systems are case-sensitive). */
    static String key(Path p) {
      String s = p.toAbsolutePath().normalize().toString();
      return java.io.File.separatorChar == '\\' ? s.toLowerCase(Locale.ROOT) : s;
    }
    static boolean same(Path a, Path b) { return key(a).equals(key(b)); }

    /** Write guard: SimKit writes only inside a project folder it is working on, and never inside the kit. */
    static Path guard(Path p) throws IOException {
      if (under(p, kit()) || same(p, kit())) throw new IOException("refused to write inside the kit folder: " + p);
      for (Path a : ALLOWED) if (under(p, a) || same(p, a)) return p.toAbsolutePath().normalize();
      throw new IOException("refused to write outside the project folder: " + p);
    }

    static boolean under(Path p, Path root) {
      String r = key(root), sep = java.io.File.separator;
      return key(p).startsWith(r.endsWith(sep) ? r : r + sep);
    }

    /** Writes the text to a temporary file in the same folder and moves it over the file (atomic where supported), so a
     *  reader sees the old or the new file and a crash leaves the old one. Windows refuses the move while the file is
     *  open for reading. The move is retried for up to 2 s, then the file is written directly. */
    static void write(Path p, String text) throws IOException {
      Path g = guard(p);
      Files.createDirectories(g.getParent());
      byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
      Path tmp = g.resolveSibling("." + g.getFileName() + ".simkit-" + Long.toHexString(System.nanoTime()) + ".tmp");
      try {
        Files.write(tmp, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        for (int k = 0; ; k++) {
          try {
            try {
              Files.move(tmp, g, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
              Files.move(tmp, g, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            break;
          } catch (java.nio.file.AccessDeniedException busy) {   // open by a reader (Windows)
            if (k >= 40) {
              Files.write(g, bytes);
              break;
            }
            try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
          }
        }
      } finally {
        Files.deleteIfExists(tmp);   // left only when the move failed
      }
      Scan.clear(g);
    }

    static void mkdirs(Path p) throws IOException {
      Files.createDirectories(guard(p));
      Scan.clear(p);
    }

    /** A folder below dir given with '/' (same text on Windows and Linux). */
    static Path inDir(Path dir, String rel) {
      Path p = dir;
      for (String part : rel.split("/")) if (!part.isEmpty()) p = p.resolve(part);
      return p;
    }

    static String read(Path p) throws IOException {
      String s = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
      return s.startsWith("\uFEFF") ? s.substring(1) : s;   // UTF-8 BOM (escaped: the source stays ASCII)
    }

    /** Directory entries matching a glob, sorted; empty if the directory does not exist. */
    static List<Path> list(Path dir, String glob) {
      List<Path> out = new ArrayList<>();
      if (!Files.isDirectory(dir)) return out;
      try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
        for (Path p : ds) out.add(p);
      } catch (IOException e) { /* treat as empty */ }
      Collections.sort(out);
      return out;
    }

    static String fileSafe(String s) { return s.replaceAll("[^A-Za-z0-9._-]+", "_"); }
  }

  /** CSV (RFC 4180 style): fields with comma, quote or newline are quoted; UTF-8 without BOM. */
  static final class Csv {
    static String q(String s) {
      if (s == null) s = "";
      boolean quote = s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r");
      return quote ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    static String row(String[] cells) {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < cells.length; i++) sb.append(i == 0 ? "" : ",").append(q(cells[i]));
      return sb.append("\r\n").toString();
    }

    static void write(Path p, String[] header, List<String[]> rows) throws IOException {
      StringBuilder sb = new StringBuilder(row(header));
      for (String[] r : rows) sb.append(row(r));
      Fs.write(p, sb.toString());
    }

    static List<String[]> parse(String s) {
      List<String[]> out = new ArrayList<>();
      List<String> row = new ArrayList<>();
      StringBuilder f = new StringBuilder();
      boolean inQ = false;
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        if (inQ) {
          if (c != '"') f.append(c);
          else if (i + 1 < s.length() && s.charAt(i + 1) == '"') { f.append('"'); i++; }
          else inQ = false;
        } else if (c == '"') {
          inQ = true;
        } else if (c == ',') {
          row.add(f.toString());
          f.setLength(0);
        } else if (c == '\n' || c == '\r') {
          if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
          row.add(f.toString());
          f.setLength(0);
          addRow(out, row);
          row = new ArrayList<>();
        } else {
          f.append(c);
        }
      }
      if (f.length() > 0 || !row.isEmpty()) { row.add(f.toString()); addRow(out, row); }
      return out;
    }

    static void addRow(List<String[]> out, List<String> row) {
      if (row.size() == 1 && row.get(0).trim().isEmpty()) return;   // blank line
      out.add(row.toArray(new String[0]));
    }
  }

  /** Formatting helpers. */
  static final class Fmt {
    static String ts() { return new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()); }
    static String iso() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()); }
    static String two(int v) { return String.format("%02d", v); }
    static String num(double v) { return String.format(Locale.ROOT, "%.6g", v); }
    static String oneLine(String s) { return s == null ? "" : s.replaceAll("[\\r\\n\\t]+", " ").trim(); }
    static String cut(String s, int n) { return s == null ? "" : s.length() <= n ? s : s.substring(0, n - 3) + "..."; }

    static double parse(String s) {
      try { return s == null ? Double.NaN : Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return Double.NaN; }
    }

    /** Value of a nullable number for display: "n/a" or %.6g. */
    static String num(Double v) { return v == null ? "n/a" : num(v.doubleValue()); }

    /** Literal for a definition (15 significant digits, no trailing zeros): 0.0001, 5, 1e-09, 101325. */
    static String lit(double v) {
      if (Double.isNaN(v) || Double.isInfinite(v)) return String.valueOf(v);
      if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.valueOf((long) v);
      String s = String.format(Locale.ROOT, "%.15g", v);
      String exp = "";
      int e = s.indexOf('e');
      if (e >= 0) { exp = s.substring(e); s = s.substring(0, e); }
      if (s.indexOf('.') >= 0) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
      return s + exp;
    }
  }

  static final class Html {
    static String esc(String s) {
      return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
  }

  /** Light formatting marks in comments and descriptions. The text stays readable as plain text in run.txt and is
   *  shown formatted in the tracker. */
  static final class Md {
    static final Pattern BULLET = Pattern.compile("^\\s*[-*•]\\s+(.*)$");
    static final Pattern NUMBER = Pattern.compile("^\\s*(\\d+)[.)]\\s+(.*)$");
    /** Text colours: [red]text[/]. Only these names count, so brackets in ordinary text ([m/s]) stay as they are. */
    static final Map<String, String> COLORS = new LinkedHashMap<>();
    static {
      COLORS.put("red", "#C0392B");
      COLORS.put("orange", "#D35400");
      COLORS.put("green", "#2E7D32");
      COLORS.put("blue", "#1F5FAF");
      COLORS.put("purple", "#6A3D9A");
      COLORS.put("grey", "#6B7580");
    }
    static final Pattern COLOR = Pattern.compile("\\[(" + String.join("|", COLORS.keySet()) + ")\\](.+?)\\[/\\]");

    /** A piece of one line with its formatting (colour: a name of COLORS, or null). */
    static final class Run {
      final String text;
      final boolean b, i, u;
      final String color;

      Run(String text, boolean b, boolean i, boolean u, String color) {
        this.text = text;
        this.b = b;
        this.i = i;
        this.u = u;
        this.color = color == null || color.isEmpty() ? null : color;
      }

      boolean same(Run o) { return b == o.b && i == o.i && u == o.u && java.util.Objects.equals(color, o.color); }
    }

    static boolean word(String s, int k) { return k >= 0 && k < s.length() && Character.isLetterOrDigit(s.charAt(k)); }

    static boolean space(String s, int k) { return k < 0 || k >= s.length() || Character.isWhitespace(s.charAt(k)); }

    static int run(String s, int k) {
      int n = 1;
      while (k + n < s.length() && s.charAt(k + n) == s.charAt(k)) n++;
      return n;
    }

    /** A mark later on the line that can close bold (2), italic (1) or underline ('_'). */
    static boolean closerAfter(String s, int from, char c, int what) {
      for (int k = from; k < s.length(); ) {
        if (s.charAt(k) != c) { k++; continue; }
        int n = run(s, k);
        boolean fits = c == '_' ? n == 2 : n <= 3 && (what == 2 ? n >= 2 : n != 2);
        if (fits && !space(s, k - 1)) return true;
        k += n;
      }
      return false;
    }

    /** Splits one line into formatted pieces. Marks: ** bold, * italic, *** both, __ underline, [red] ... [/] colour.
     *  A mark counts only where it can open (text right after it and a closing mark later) or close (text right before
     *  it). Elsewhere it is ordinary text, as in 2*3, a ** b or [m/s]. */
    static List<Run> runs(String s) {
      Set<Integer> plainAt = new HashSet<>();   // opening marks that were never closed: ordinary text
      for (int pass = 0; ; pass++) {
        List<Run> out = new ArrayList<>();
        boolean b = false, it = false, u = false;
        String col = null;
        int bAt = -1, iAt = -1, uAt = -1, cAt = -1;
        StringBuilder t = new StringBuilder();
        int k = 0;
        while (k < s.length()) {
          char c = s.charAt(k);
          int n = c == '*' || c == '_' ? run(s, k) : 1;
          boolean mark = false;
          if (!plainAt.contains(k) && pass < 50) {
            if (c == '*' && n <= 3) {
              boolean wb = n >= 2, wi = n != 2, ok = true;
              if (wb) ok &= b ? !space(s, k - 1) : !space(s, k + n) && closerAfter(s, k + n, '*', 2);
              if (wi) ok &= it ? !space(s, k - 1) && (n == 3 || !word(s, k + n))
                  : !space(s, k + n) && closerAfter(s, k + n, '*', 1) && (n == 3 || !word(s, k - 1));
              if (ok) {
                mark = true;
                flush(out, t, b, it, u, col);
                if (wb) { b = !b; bAt = k; }
                if (wi) { it = !it; iAt = k; }
              }
            } else if (c == '_' && n == 2) {
              if (u ? !space(s, k - 1) : !space(s, k + n) && closerAfter(s, k + n, '_', 0)) {
                mark = true;
                flush(out, t, b, it, u, col);
                u = !u;
                uAt = k;
              }
            } else if (c == '[') {
              if (col != null && s.startsWith("[/]", k)) {
                mark = true;
                flush(out, t, b, it, u, col);
                col = null;
                n = 3;
              } else if (col == null) {
                int e = s.indexOf(']', k);
                String name = e > k ? s.substring(k + 1, e) : "";
                if (COLORS.containsKey(name) && s.indexOf("[/]", e) > e) {
                  mark = true;
                  flush(out, t, b, it, u, col);
                  col = name;
                  cAt = k;
                  n = e + 1 - k;
                }
              }
            }
          }
          if (!mark) t.append(s, k, k + n);
          k += n;
        }
        flush(out, t, b, it, u, col);
        if (!b && !it && !u && col == null) return out;
        if (b) plainAt.add(bAt);   // unclosed opening mark: treat it as text and parse again
        if (it) plainAt.add(iAt);
        if (u) plainAt.add(uAt);
        if (col != null) plainAt.add(cAt);
      }
    }

    static void flush(List<Run> out, StringBuilder t, boolean b, boolean i, boolean u, String col) {
      if (t.length() == 0) return;
      out.add(new Run(t.toString(), b, i, u, col));
      t.setLength(0);
    }

    /** Formatted pieces back into one line with marks (the reverse of runs). A space at the edge of a formatted piece
     *  is left out of it, and italic inside a word takes the whole word, so that the marks read back the same. */
    static String line(List<Run> rs) {
      StringBuilder all = new StringBuilder();
      for (Run r : rs) all.append(r.text);
      String t = all.toString();
      int n = t.length();
      boolean[] B = new boolean[n], I = new boolean[n], U = new boolean[n];
      String[] C = new String[n];
      int k = 0;
      for (Run r : rs) for (int j = 0; j < r.text.length(); j++, k++) { B[k] = r.b; I[k] = r.i; U[k] = r.u; C[k] = r.color; }
      for (k = 0; k < n; k++) {
        if (!Character.isWhitespace(t.charAt(k))) continue;
        int p = k - 1, q = k + 1;
        while (p >= 0 && Character.isWhitespace(t.charAt(p))) p--;
        while (q < n && Character.isWhitespace(t.charAt(q))) q++;
        boolean in = p >= 0 && q < n;
        B[k] = in && B[p] && B[q];
        I[k] = in && I[p] && I[q];
        U[k] = in && U[p] && U[q];
        C[k] = in && C[p] != null && C[p].equals(C[q]) ? C[p] : null;
      }
      for (k = 0; k < n; k++) {   // italic: whole words
        if (!I[k]) continue;
        int a = k, e = k;
        while (e < n && I[e]) e++;
        while (a > 0 && Character.isLetterOrDigit(t.charAt(a - 1))) I[--a] = true;
        while (e < n && Character.isLetterOrDigit(t.charAt(e))) I[e++] = true;
        k = e;
      }
      StringBuilder o = new StringBuilder();
      for (k = 0; k <= n; k++) {
        boolean pb = k > 0 && B[k - 1], pi = k > 0 && I[k - 1], pu = k > 0 && U[k - 1];
        boolean cb = k < n && B[k], ci = k < n && I[k], cu = k < n && U[k];
        String pc = k > 0 ? C[k - 1] : null, cc = k < n ? C[k] : null;
        if (pc != null && !pc.equals(cc)) o.append("[/]");
        if (pu != cu) o.append("__");
        if (pb != cb) o.append("**");
        if (pi != ci) o.append('*');
        if (cc != null && !cc.equals(pc)) o.append('[').append(cc).append(']');
        if (k < n) o.append(t.charAt(k));
      }
      return o.toString();
    }

    /** One line: HTML-escaped, with **bold**, __underline__, *italic* and [colour]text[/]. */
    static String inline(String s) {
      StringBuilder h = new StringBuilder();
      for (Run r : runs(s)) {
        String x = Html.esc(r.text);
        if (r.i) x = "<i>" + x + "</i>";
        if (r.b) x = "<b>" + x + "</b>";
        if (r.u) x = "<u>" + x + "</u>";
        if (r.color != null) x = "<font color='" + COLORS.get(r.color) + "'>" + x + "</font>";
        h.append(x);
      }
      return h.toString();
    }

    static String unmark(String s) {
      StringBuilder t = new StringBuilder();
      for (Run r : runs(s)) t.append(r.text);
      return t.toString();
    }

    /** The whole text as HTML: paragraphs (blank line between), line breaks, bullet and numbered lists. */
    static String toHtml(String text) {
      if (text == null || text.trim().isEmpty()) return "";
      StringBuilder out = new StringBuilder();
      String list = null;
      boolean para = false;
      for (String line : text.split("\n", -1)) {
        Matcher b = BULLET.matcher(line), n = NUMBER.matcher(line);
        String kind = b.matches() ? "ul" : n.matches() ? "ol" : null;
        if (kind != null) {
          if (para) { out.append("</p>"); para = false; }
          if (!kind.equals(list)) {
            if (list != null) out.append("</").append(list).append('>');
            out.append('<').append(kind).append('>');
            list = kind;
          }
          out.append("<li>").append(inline(kind.equals("ul") ? b.group(1) : n.group(2))).append("</li>");
          continue;
        }
        if (list != null) { out.append("</").append(list).append('>'); list = null; }
        if (line.trim().isEmpty()) {
          if (para) { out.append("</p>"); para = false; }
          continue;
        }
        out.append(para ? "<br>" : "<p>").append(inline(line));
        para = true;
      }
      if (list != null) out.append("</").append(list).append('>');
      if (para) out.append("</p>");
      return out.toString();
    }

    static List<String> lines(String text) {
      List<String> out = new ArrayList<>();
      if (text != null) for (String l : text.split("\n")) if (!l.trim().isEmpty()) out.add(l);
      return out;
    }

    /** The first line formatted, for a table cell ("&bull; " for a bullet, "1. " kept). */
    static String firstLineHtml(String text) {
      List<String> ls = lines(text);
      if (ls.isEmpty()) return "";
      Matcher b = BULLET.matcher(ls.get(0)), n = NUMBER.matcher(ls.get(0));
      if (b.matches()) return "&bull; " + inline(b.group(1));
      if (n.matches()) return Html.esc(n.group(1)) + ". " + inline(n.group(2));
      return inline(ls.get(0).trim());
    }

    /** Text without the marks on one line (lines joined by " / "), for one-line places. */
    static String plain(String text) {
      List<String> parts = new ArrayList<>();
      for (String l : lines(text)) {
        Matcher b = BULLET.matcher(l);
        String t = b.matches() ? "• " + b.group(1) : l.trim();
        parts.add(unmark(t));
      }
      return String.join(" / ", parts);
    }
  }

  /** Swing dialogs (interactive mode only). Cancel/close throws Cancel. */
  static final class Ui {
    /** Opens a URL in the default browser with java.awt.Desktop, else xdg-open (RHEL sessions without Desktop support,
     *  e.g. some X11 or VNC sessions), else "start" on Windows. */
    static void browse(String url) throws Exception {
      URI u = new URI(url);
      try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
          Desktop.getDesktop().browse(u);
          return;
        }
      } catch (Throwable t) { /* fall through to the OS command */ }
      String[] cmd = Fs.WINDOWS ? new String[] {"rundll32", "url.dll,FileProtocolHandler", url}
          : new String[] {"xdg-open", url};
      new ProcessBuilder(cmd).redirectErrorStream(true).start();
    }

    /** The STAR-CCM+ main window (largest visible frame), so SimKit windows float over it; null if none. */
    static java.awt.Frame owner() {
      java.awt.Frame best = null;
      long area = -1;
      for (java.awt.Frame f : java.awt.Frame.getFrames()) {
        if (!f.isVisible()) continue;
        long a = (long) f.getWidth() * f.getHeight();
        if (a > area) { area = a; best = f; }
      }
      return best;
    }

    /** Runs a dialog on the Swing thread (tools run in a background thread) and returns its result. */
    static <T> T edt(java.util.function.Supplier<T> s) {
      if (javax.swing.SwingUtilities.isEventDispatchThread()) return s.get();
      final Object[] box = new Object[1];
      final RuntimeException[] err = new RuntimeException[1];
      try {
        javax.swing.SwingUtilities.invokeAndWait(() -> {
          try { box[0] = s.get(); } catch (RuntimeException e) { err[0] = e; }
        });
      } catch (Exception e) {
        throw new Cancel("dialog interrupted (" + e + ")");
      }
      if (err[0] != null) throw err[0];
      @SuppressWarnings("unchecked") T r = (T) box[0];
      return r;
    }

    /** Result text in a floating window (does not block STAR-CCM+ or SimKit). */
    static void showText(String title, String text) {
      edt(() -> {
        JDialog w = new JDialog(owner(), title, java.awt.Dialog.ModalityType.MODELESS);
        w.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        JPanel p = new JPanel(new BorderLayout(4, 4));
        p.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        p.add(scroll(text), BorderLayout.CENTER);
        JButton ok = new JButton("Close");
        ok.addActionListener(e -> w.dispose());
        JPanel s = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT));
        s.add(ok);
        p.add(s, BorderLayout.SOUTH);
        w.setContentPane(p);
        w.pack();
        w.setLocationRelativeTo(owner());
        Env.track(w);
        w.setVisible(true);
        return null;
      });
    }

    /** Group headings of grouped lists: a darker band with a line above; sub-groups in a lighter band. */
    static final java.awt.Color GROUP_BG = new java.awt.Color(0xE4, 0xE9, 0xF0), SUB_BG = new java.awt.Color(0xF1, 0xF4, 0xF8),
        GROUP_LINE = new java.awt.Color(0xC9, 0xD2, 0xDD);
    static final int GROUP_H = 30, SUB_H = 26;

    /** Border of a heading cell: a line above the main headings (not on the first row) and the left indent. */
    static javax.swing.border.Border groupBorder(boolean sub, int row, int left) {
      javax.swing.border.Border pad = BorderFactory.createEmptyBorder(0, left, 0, 4);
      return sub || row == 0 ? pad : BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, GROUP_LINE), pad);
    }

    /** Heading text: a main heading in capitals, a sub-group as it is; the count in grey. */
    static String groupText(String label, boolean sub, String count, boolean folded) {
      return "<html><b>" + (folded ? "\u25B8 " : "\u25BE ") + Html.esc(sub ? label : label.toUpperCase(Locale.ROOT)) + "</b>&nbsp;&nbsp;"
          + "<font color='#6B7580'>" + Html.esc(count) + "</font></html>";
    }

    static final java.awt.Color BLUE = new java.awt.Color(0x1F, 0x5F, 0xAF), MUTED = new java.awt.Color(0x6B, 0x75, 0x80),
        RED = new java.awt.Color(0xB0, 0x20, 0x20), LINE = new java.awt.Color(0xD5, 0xD9, 0xDE), PALE = new java.awt.Color(0xF0, 0xF6, 0xFD);

    /** Text of rows that cannot be made, frame and row lines, selected row, group rows and table headers. */
    static final java.awt.Color FAINT = new java.awt.Color(0x8A, 0x93, 0x9E), RULE = new java.awt.Color(0xE3, 0xE7, 0xEC),
        SEL = new java.awt.Color(0xE3, 0xEE, 0xFB), BAND = new java.awt.Color(0xF5, 0xF6, 0xF8), AMBER = new java.awt.Color(0x8A, 0x5A, 0x00),
        GREEN = new java.awt.Color(0x2E, 0x6B, 0x2E);
    /** Status pills: fill and text. */
    static final java.awt.Color[] PILL_GREEN = {new java.awt.Color(0xDD, 0xF2, 0xDF), GREEN},
        PILL_BLUE = {new java.awt.Color(0xDC, 0xEB, 0xFF), new java.awt.Color(0x1F, 0x4E, 0x9A)},
        PILL_AMBER = {new java.awt.Color(0xFF, 0xF1, 0xD6), AMBER};

    /** First letter upper case (display of keys such as "area average"). */
    static String cap(String s) {
      return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** A toggle drawn as a rounded chip: pale blue with a blue frame when on, white with a grey frame when off; a second
     *  frame shows the keyboard focus. */
    static javax.swing.JToggleButton chip(String text) {
      final javax.swing.JToggleButton b = new javax.swing.JToggleButton(text) {
        private static final long serialVersionUID = 1L;
        @Override protected void paintComponent(java.awt.Graphics g) {
          java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
          g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
          boolean on = isSelected();
          g2.setColor(on ? PALE : java.awt.Color.WHITE);
          g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
          g2.setColor(on ? BLUE : getModel().isRollover() ? FAINT : LINE);
          g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
          if (isFocusOwner()) {
            g2.setColor(BLUE);
            g2.drawRoundRect(2, 2, getWidth() - 5, getHeight() - 5, 9, 9);
          }
          g2.dispose();
          super.paintComponent(g);
        }
      };
      b.setContentAreaFilled(false);
      b.setBorderPainted(false);
      b.setFocusPainted(false);
      b.setOpaque(false);
      b.setRolloverEnabled(true);
      b.setMargin(new java.awt.Insets(3, 10, 3, 10));
      b.setFont(b.getFont().deriveFont(Font.PLAIN));
      b.setForeground(new java.awt.Color(0x33, 0x3A, 0x44));
      b.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
      b.addItemListener(e -> b.setForeground(b.isSelected() ? BLUE : new java.awt.Color(0x33, 0x3A, 0x44)));
      b.addFocusListener(new java.awt.event.FocusAdapter() {
        @Override public void focusGained(java.awt.event.FocusEvent e) { b.repaint(); }
        @Override public void focusLost(java.awt.event.FocusEvent e) { b.repaint(); }
      });
      return b;
    }

    /** A panel whose children flow left to right and wrap within the given width. */
    static JPanel flow(final int width) {
      return new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 4)) {
        private static final long serialVersionUID = 1L;
        @Override public java.awt.Dimension getPreferredSize() {
          int x = 4, y = 4, row = 0;
          for (java.awt.Component c : getComponents()) {
            if (!c.isVisible()) continue;
            java.awt.Dimension d = c.getPreferredSize();
            if (x > 4 && x + d.width + 4 > width) { y += row + 4; x = 4; row = 0; }
            x += d.width + 4;
            row = Math.max(row, d.height);
          }
          return new java.awt.Dimension(width, y + row + 4);
        }
        @Override public java.awt.Dimension getMaximumSize() { return getPreferredSize(); }
      };
    }

    /** A tab of a window: plain text, a blue bar under the chosen one. */
    static JButton tab(String text) {
      JButton b = new JButton(text);
      b.setContentAreaFilled(false);
      b.setFocusPainted(true);
      b.setFont(b.getFont().deriveFont(b.getFont().getSize2D() + 1f));
      b.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
      tabOn(b, false);
      return b;
    }

    static void tabOn(JButton b, boolean on) {
      b.setForeground(on ? java.awt.Color.BLACK : MUTED);
      b.setFont(b.getFont().deriveFont(on ? Font.BOLD : Font.PLAIN));
      b.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 3, 0, on ? BLUE : java.awt.Color.WHITE),
          BorderFactory.createEmptyBorder(6, 12, 6, 12)));
    }

    /** The second button of a window (Close, Cancel): white, grey frame, plain text. */
    static JButton secondary(String text) {
      JButton b = new JButton(text);
      b.setFont(b.getFont().deriveFont(Font.PLAIN));
      b.setForeground(java.awt.Color.BLACK);
      b.setBackground(java.awt.Color.WHITE);
      b.setOpaque(true);
      b.setContentAreaFilled(false);
      b.setFocusPainted(true);
      b.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE), BorderFactory.createEmptyBorder(5, 16, 5, 16)));
      return b;
    }

    /** Table cell with a small rounded status label followed by a detail text, or the detail only when pill is null.
     *  The cell background is the row background, so the selection shows. */
    static class PillCell extends JLabel {
      private static final long serialVersionUID = 1L;
      String pill, detail;
      java.awt.Color fill, pillFg, detailFg;

      PillCell() { setOpaque(true); }

      PillCell set(String pill, java.awt.Color[] colours, String detail, java.awt.Color detailFg) {
        this.pill = pill;
        this.fill = colours == null ? null : colours[0];
        this.pillFg = colours == null ? null : colours[1];
        this.detail = detail;
        this.detailFg = detailFg;
        setToolTipText(null);
        return this;
      }

      @Override protected void paintComponent(java.awt.Graphics g) {
        java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
        g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setColor(getBackground());
        g2.fillRect(0, 0, getWidth(), getHeight());
        int x = 8;
        if (pill != null) {
          java.awt.Font f = getFont().deriveFont(Font.PLAIN, getFont().getSize2D() - 1f);
          g2.setFont(f);
          java.awt.FontMetrics fm = g2.getFontMetrics();
          int h = fm.getHeight() + 4, w = fm.stringWidth(pill) + 16;
          g2.setColor(fill);
          g2.fillRoundRect(x, (getHeight() - h) / 2, w, h, h - 4, h - 4);
          g2.setColor(pillFg);
          g2.drawString(pill, x + 8, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
          x += w + 6;
        }
        if (detail != null && !detail.isEmpty()) {
          g2.setFont(getFont().deriveFont(Font.PLAIN));
          java.awt.FontMetrics fm = g2.getFontMetrics();
          g2.setColor(detailFg == null ? MUTED : detailFg);
          g2.drawString(detail, x, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
        }
        g2.dispose();
      }
    }

    /** Keys ("A / B / C") of the expanded nodes of the trees in the STAR-CCM+ windows, or null when not readable.
     *  Swing thread. The simulation tree has no API: its Swing trees are read. */
    static Set<String> treeState() {
      if (GraphicsEnvironment.isHeadless()) return null;
      Set<String> out = new HashSet<>();
      try {
        for (java.awt.Window w : java.awt.Window.getWindows()) if (w.isShowing()) walkTrees(w, out, null);
      } catch (Throwable t) {
        return null;
      }
      return out;
    }

    /** Folds the tree nodes that are expanded now and were not in 'before'. Any thread; runs on the Swing thread. */
    static void restoreTree(final Set<String> before) {
      if (before == null) return;
      javax.swing.SwingUtilities.invokeLater(() -> {
        try {
          for (java.awt.Window w : java.awt.Window.getWindows()) if (w.isShowing()) walkTrees(w, null, before);
        } catch (Throwable t) { /* the tree is the window's own: never fail the tool for it */ }
      });
    }

    /** The name a tree node shows (a NetBeans node: its display name). */
    static String nodeName(Object node) {
      Object d = Reflect.tryCall(node, "getDisplayName");
      return String.valueOf(d != null ? d : node).replaceAll("<[^>]*>", "").trim();
    }

    static String pathKey(javax.swing.tree.TreePath p) {
      StringBuilder b = new StringBuilder();
      for (Object o : p.getPath()) b.append(b.length() == 0 ? "" : " / ").append(nodeName(o));
      return b.toString();
    }

    /** Reads (collect) or folds back (before) the expanded nodes of JTrees and NetBeans Outlines (tree tables). */
    static void walkTrees(java.awt.Container c, Set<String> collect, Set<String> before) {
      for (java.awt.Component k : c.getComponents()) {
        if (k instanceof javax.swing.JTree) {
          javax.swing.JTree tree = (javax.swing.JTree) k;
          for (int r = tree.getRowCount() - 1; r >= 0; r--) {   // from the bottom: the rows above keep their index
            javax.swing.tree.TreePath p = tree.getPathForRow(r);
            if (p == null || !tree.isExpanded(p)) continue;
            if (collect != null) collect.add(pathKey(p));
            else if (!before.contains(pathKey(p))) tree.collapsePath(p);
          }
        } else if (k instanceof JTable && k.getClass().getName().contains("Outline")) {
          JTable o = (JTable) k;
          Object cache = Reflect.tryCall(o, "getLayoutCache");
          java.lang.reflect.Method row = null;
          try { if (cache != null) row = cache.getClass().getMethod("getPathForRow", int.class); } catch (Throwable t) { /* not an Outline */ }
          for (int r = o.getRowCount() - 1; r >= 0 && row != null; r--) {
            Object p;
            try { p = row.invoke(cache, r); } catch (Throwable t) { p = null; }
            if (!(p instanceof javax.swing.tree.TreePath) || !Boolean.TRUE.equals(Reflect.tryCall(o, "isExpanded", p))) continue;
            String key = pathKey((javax.swing.tree.TreePath) p);
            if (collect != null) collect.add(key);
            else if (!before.contains(key)) Reflect.tryCall(o, "collapsePath", p);
          }
        } else if (k instanceof java.awt.Container) {
          walkTrees((java.awt.Container) k, collect, before);
        }
      }
    }

    /** A check mark cell (a row already in the simulation). */
    static JLabel doneCell() {
      JLabel l = new JLabel("✓", javax.swing.SwingConstants.CENTER);
      l.setOpaque(true);
      l.setForeground(GREEN);
      l.setFont(l.getFont().deriveFont(Font.BOLD));
      return l;
    }

    /** The one main button of a window: blue, white bold text. */
    static JButton primary(String text) {
      JButton b = new JButton(text);
      b.setFont(b.getFont().deriveFont(Font.BOLD));
      b.setForeground(java.awt.Color.WHITE);
      b.setBackground(BLUE);
      b.setOpaque(true);
      b.setBorderPainted(false);
      b.setFocusPainted(false);
      b.setMargin(new java.awt.Insets(5, 16, 5, 16));
      return b;
    }

    /** A button that looks like a link. */
    static JButton link(String text) {
      JButton b = new JButton(text);
      b.setForeground(BLUE);
      b.setContentAreaFilled(false);
      b.setBorderPainted(false);
      b.setFocusPainted(false);
      b.setMargin(new java.awt.Insets(0, 2, 0, 2));
      b.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
      return b;
    }

    static JLabel muted(String text) {
      JLabel l = new JLabel(text);
      l.setForeground(MUTED);
      return l;
    }

    /** A text field with a grey hint while it is empty. */
    static JTextField hintField(String text, final String hint, int cols) {
      return new JTextField(text, cols) {
        private static final long serialVersionUID = 1L;
        @Override protected void paintComponent(java.awt.Graphics g) {
          super.paintComponent(g);
          if (getText().isEmpty() && !isFocusOwner()) {
            java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
            g2.setColor(new java.awt.Color(0xA8, 0xB0, 0xBA));
            g2.setFont(getFont().deriveFont(Font.ITALIC));
            java.awt.FontMetrics fm = g2.getFontMetrics();
            g2.drawString(hint, getInsets().left + 2, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
          }
        }
      };
    }

    /** White panels everywhere (a component with the client property "simkit.bg" keeps its own colour). */
    static void white(java.awt.Component c) {
      if (c instanceof javax.swing.JComponent && ((javax.swing.JComponent) c).getClientProperty("simkit.bg") != null) return;
      if (c instanceof JPanel || c instanceof javax.swing.JCheckBox || c instanceof javax.swing.JRadioButton) c.setBackground(java.awt.Color.WHITE);
      if (c instanceof java.awt.Container) for (java.awt.Component k : ((java.awt.Container) c).getComponents()) white(k);
    }

    /** Modal window with title, grey line, body, a red line for problems, Cancel and one blue button (Enter).
     *  'check' runs on the button: a message keeps the window open (nothing typed is lost), null closes it. */
    static boolean sheet(String title, String sub, javax.swing.JComponent body, final JButton ok, final java.util.function.Supplier<String> check) {
      return sheet(title, sub, body, ok, check, null);
    }

    /** The same, with a second, rarer action as a link at the bottom left (it closes the window like the main button). */
    static boolean sheet(String title, String sub, javax.swing.JComponent body, final JButton ok, final java.util.function.Supplier<String> check,
        final JButton extra) {
      return edt(() -> {
        final JDialog d = new JDialog(owner(), "SimKit", java.awt.Dialog.ModalityType.MODELESS);
        d.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        final boolean[] done = {false};
        JPanel root = new JPanel(new BorderLayout(0, 14));
        root.setBorder(BorderFactory.createEmptyBorder(16, 20, 14, 20));
        JPanel head = new JPanel();
        head.setLayout(new javax.swing.BoxLayout(head, javax.swing.BoxLayout.Y_AXIS));
        JLabel t = new JLabel(title);
        t.setFont(t.getFont().deriveFont(Font.BOLD, 17f));
        head.add(t);
        if (sub != null && !sub.isEmpty()) {
          head.add(javax.swing.Box.createVerticalStrut(3));
          head.add(muted(sub));
        }
        root.add(head, BorderLayout.NORTH);
        root.add(body, BorderLayout.CENTER);
        final JLabel msg = new JLabel(" ");
        msg.setForeground(RED);
        final boolean stay = Boolean.TRUE.equals(ok.getClientProperty("simkit.stay"));   // the button acts and the window stays open
        JButton cancel = secondary(stay ? "Close" : "Cancel");
        cancel.addActionListener(e -> d.dispose());
        if (!stay) {
          ok.addActionListener(e -> {
            String m = check == null ? null : check.get();
            if (m != null) {
              msg.setText(m);
              return;
            }
            done[0] = true;
            d.dispose();
          });
        }
        JPanel btns = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 0));
        btns.add(cancel);
        btns.add(ok);
        JPanel bottom = new JPanel(new BorderLayout(10, 0));
        if (extra != null) {
          bottom.add(extra, BorderLayout.WEST);
          JPanel col = new JPanel(new BorderLayout(0, 6));
          col.add(msg, BorderLayout.NORTH);
          col.add(bottom, BorderLayout.CENTER);
          bottom.add(btns, BorderLayout.EAST);
          root.add(col, BorderLayout.SOUTH);
        } else {
          Object status = ok.getClientProperty("simkit.status");
          bottom.add(status instanceof JLabel ? (JLabel) status : msg, BorderLayout.CENTER);
          bottom.add(btns, BorderLayout.EAST);
        }
        if (extra == null) root.add(bottom, BorderLayout.SOUTH);
        white(root);
        root.setBackground(java.awt.Color.WHITE);
        d.setContentPane(root);
        if (!stay) d.getRootPane().setDefaultButton(ok);
        d.getRootPane().registerKeyboardAction(e -> {   // Esc clears a search field first, else closes the window
          java.awt.Component f = d.getFocusOwner();
          if (f instanceof JTextField && !((JTextField) f).getText().isEmpty() && ((JTextField) f).getClientProperty("simkit.esc.close") == null) {
            ((JTextField) f).setText("");
          }
          else d.dispose();
        }, javax.swing.KeyStroke.getKeyStroke("ESCAPE"),
            javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW);
        d.pack();
        d.setLocationRelativeTo(owner());
        Env.track(d);
        // Modeless, so STAR-CCM+ stays usable. The secondary loop keeps the Swing events running and returns when
        // the window is closed, so the caller still gets the answer as with a modal dialog.
        final java.awt.SecondaryLoop loop = java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        d.addWindowListener(new java.awt.event.WindowAdapter() {
          @Override public void windowClosed(java.awt.event.WindowEvent e) {
            System.getProperties().remove(SHEET_KEY, d);
            loop.exit();
          }
        });
        System.getProperties().put(SHEET_KEY, d);
        d.setVisible(true);
        loop.enter();
        return done[0];
      });
    }

    /** System property holding the open tool window, shared by every play of the macro. */
    static final String SHEET_KEY = "simkit.sheet";

    /** Brings the open tool window to the front, if there is one. */
    static void frontSheet() {
      javax.swing.SwingUtilities.invokeLater(() -> {
        Object w = System.getProperties().get(SHEET_KEY);
        if (w instanceof java.awt.Window && ((java.awt.Window) w).isDisplayable()) {
          ((java.awt.Window) w).setVisible(true);
          ((java.awt.Window) w).toFront();
        }
      });
    }

    /** A choice drawn as a card: title and one grey line; the chosen one has a blue frame. */
    static JPanel card(String title, String line) {
      JPanel p = new JPanel();
      p.setLayout(new javax.swing.BoxLayout(p, javax.swing.BoxLayout.Y_AXIS));
      p.putClientProperty("simkit.bg", Boolean.TRUE);
      JLabel t = new JLabel(title);
      t.setFont(t.getFont().deriveFont(Font.BOLD, 14f));
      p.add(t);
      p.add(javax.swing.Box.createVerticalStrut(3));
      JLabel l = muted(line);
      p.add(l);
      p.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
      chosen(p, false);
      return p;
    }

    static void chosen(JPanel card, boolean on) {
      card.setBackground(on ? PALE : java.awt.Color.WHITE);
      card.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(on ? BLUE : LINE, on ? 2 : 1),
          BorderFactory.createEmptyBorder(on ? 9 : 10, on ? 13 : 14, on ? 9 : 10, on ? 13 : 14)));
    }

    /** OK / Cancel form around a panel; true on OK. */
    static boolean form(String title, JPanel p) {
      return edt(() -> JOptionPane.showConfirmDialog(owner(), p, title, JOptionPane.OK_CANCEL_OPTION,
          JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION);
    }

    static boolean confirm(String title, String msg) {
      return edt(() -> JOptionPane.showConfirmDialog(owner(), msg, title, JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION);
    }

    static String choose(String title, String msg, String[] options, String def) {
      if (options.length == 0) throw new Cancel("nothing to choose from");
      Object r = edt(() -> JOptionPane.showInputDialog(owner(), msg, title, JOptionPane.QUESTION_MESSAGE, null, options,
          def != null ? def : options[0]));
      if (r == null) throw new Cancel(null);
      return (String) r;
    }

    static String text(String title, String msg, String def) {
      Object r = edt(() -> JOptionPane.showInputDialog(owner(), msg, title, JOptionPane.QUESTION_MESSAGE, null, null, def));
      if (r == null) throw new Cancel(null);
      return String.valueOf(r).trim();
    }

    static int option(String title, String msg, String[] opts) {
      int r = edt(() -> JOptionPane.showOptionDialog(owner(), msg, title, JOptionPane.DEFAULT_OPTION,
          JOptionPane.QUESTION_MESSAGE, null, opts, opts[0]));
      if (r < 0) throw new Cancel(null);
      return r;
    }

    static int[] pick(String title, String msg, String[] items, boolean multi) {
      return edt(() -> {
        JList<String> list = new JList<>(items);
        list.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        list.setSelectionMode(multi ? ListSelectionModel.MULTIPLE_INTERVAL_SELECTION : ListSelectionModel.SINGLE_SELECTION);
        if (multi) list.setSelectionInterval(0, items.length - 1); else list.setSelectedIndex(0);
        JScrollPane sp = new JScrollPane(list);
        sp.setPreferredSize(new java.awt.Dimension(820, 360));
        JPanel p = new JPanel(new BorderLayout(4, 4));
        p.add(new JLabel(msg), BorderLayout.NORTH);
        p.add(sp, BorderLayout.CENTER);
        int r = JOptionPane.showConfirmDialog(owner(), p, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (r != JOptionPane.OK_OPTION || list.isSelectionEmpty()) throw new Cancel(null);
        return list.getSelectedIndices();
      });
    }

    static Path chooseDir(String title, Path dir) {
      return edt(() -> {
        JFileChooser fc = new JFileChooser(dir.toFile());
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle(title);
        if (fc.showOpenDialog(owner()) != JFileChooser.APPROVE_OPTION) throw new Cancel(null);
        return fc.getSelectedFile().toPath().toAbsolutePath().normalize();
      });
    }

    static Path chooseFile(Path dir) {
      return edt(() -> {
        JFileChooser fc = new JFileChooser(dir.toFile());
        if (fc.showOpenDialog(owner()) != JFileChooser.APPROVE_OPTION) throw new Cancel(null);
        return fc.getSelectedFile().toPath();
      });
    }

    static JScrollPane scroll(String text) {
      JTextArea ta = new JTextArea(text);
      ta.setEditable(false);
      ta.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
      JScrollPane sp = new JScrollPane(ta);
      sp.setPreferredSize(new java.awt.Dimension(940, 480));
      return sp;
    }
  }

  /** Reflection for getters whose name in STAR-CCM+ 2402 is not certain, since the macro recorder never records getters. */
  static final class Reflect {
    /** Calls a public method by name with matching argument types; null on any failure or if not found. */
    static Object tryCall(Object target, String method, Object... args) {
      if (target == null) return null;
      for (java.lang.reflect.Method m : target.getClass().getMethods()) {
        if (!m.getName().equals(method) || m.getParameterCount() != args.length) continue;
        Class<?>[] pt = m.getParameterTypes();
        boolean ok = true;
        for (int i = 0; i < pt.length; i++) if (pt[i].isPrimitive() || !pt[i].isInstance(args[i])) ok = false;
        if (!ok) continue;
        try {
          m.setAccessible(true);
          return m.invoke(target, args);
        } catch (Throwable t) {
          return null;
        }
      }
      return null;
    }

    /** Public method 'name' whose parameters accept 'args' (boxed values for primitive parameters); null if none. */
    static java.lang.reflect.Method find(Class<?> c, String name, Object[] args) {
      for (java.lang.reflect.Method m : c.getMethods()) {
        if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
        Class<?>[] pt = m.getParameterTypes();
        boolean ok = true;
        for (int i = 0; i < pt.length && ok; i++) ok = accepts(pt[i], args[i]);
        if (ok) return m;
      }
      return null;
    }

    static boolean accepts(Class<?> p, Object a) {
      if (!p.isPrimitive()) return a == null || p.isInstance(a);
      if (a == null) return false;
      return (p == double.class && a instanceof Double) || (p == int.class && a instanceof Integer)
          || (p == boolean.class && a instanceof Boolean) || (p == long.class && a instanceof Long)
          || (p == float.class && a instanceof Float);
    }

    /** True if 'o' has a public method 'name' with exactly these parameter types (or supertypes of them). */
    static boolean has(Object o, String name, Class<?>... types) {
      if (o == null) return false;
      for (java.lang.reflect.Method m : o.getClass().getMethods()) {
        if (!m.getName().equals(name) || m.getParameterCount() != types.length) continue;
        Class<?>[] pt = m.getParameterTypes();
        boolean ok = true;
        for (int i = 0; i < pt.length && ok; i++) ok = pt[i].isAssignableFrom(types[i]);
        if (ok) return true;
      }
      return false;
    }

    /** Calls a public method like tryCall, but throws with a readable reason instead of returning null:
     *  NoSuchMethodException "Class.name/argc", or the exception thrown inside the method. */
    static Object invoke(Object target, String name, Object... args) throws Exception {
      if (target == null) throw new IllegalStateException("no object to call " + name + "() on");
      java.lang.reflect.Method m = find(target.getClass(), name, args);
      if (m == null) throw new NoSuchMethodException(target.getClass().getSimpleName() + "." + name + "/" + args.length);
      try {
        try {
          return m.invoke(target, args);
        } catch (IllegalAccessException e) {   // public method of a non-public implementation class
          m.setAccessible(true);
          return m.invoke(target, args);
        }
      } catch (java.lang.reflect.InvocationTargetException e) {
        Throwable c = e.getCause() == null ? e : e.getCause();
        throw c instanceof Exception ? (Exception) c : new RuntimeException(c);
      }
    }

    /** Class by fully qualified name (macro class loader first, then the context loader); null if not found. */
    static Class<?> cls(String name) {
      try { return Class.forName(name, false, SimKit.class.getClassLoader()); } catch (Throwable t) { /* next */ }
      try {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl != null) return Class.forName(name, false, cl);
      } catch (Throwable t) { /* not found */ }
      return null;
    }

    /** A Number result as Double; null otherwise. */
    static Double num(Object o) { return o instanceof Number ? Double.valueOf(((Number) o).doubleValue()) : null; }

    /** Elements of a Collection, Iterable or array result. */
    static List<Object> items(Object res) {
      List<Object> out = new ArrayList<>();
      if (res instanceof Iterable) for (Object o : (Iterable<?>) res) out.add(o);
      else if (res instanceof Object[]) out.addAll(Arrays.asList((Object[]) res));
      else if (res != null) out.add(res);
      return out;
    }
  }
}
