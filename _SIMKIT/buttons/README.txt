SimKit toolbar buttons
======================
One small macro per button. Each one finds the SimKit root from its own location (the folder above buttons/)
and runs the current version of the tool, so the buttons never need updating when the kit changes. A button names
its tool (TOOL = "TRACKER" ...; empty = the SimKit window). The Standard scenes button was removed (2026-11-14):
play SimKit_InstallButtons.java again to take it off the toolbar.

  SimKit_Menu.java             the SimKit window (all tools)
  SimKit_SaveNewVersion.java   Save as new run (the next run of the project; starts the project the first time)
  SimKit_RunOnCluster.java     Run on cluster (saves, then submits with the team's command)
  SimKit_Names.java            Names
  SimKit_StandardReports.java  Reports (standard reports; reports per object)
  SimKit_MeshStudy.java        Mesh study
  SimKit_HeatMap.java          Heat map
  SimKit_CaseTracker.java      Tracker
  SimKit_Calculators.java      Calculators

  SimKit_InstallButtons.java   puts the buttons above on a SimKit toolbar (play once per user)
  icons/                       16 x 16 icon of each button

Set-up (each user, once per STAR-CCM+ version): File > Macro > Play Macro > <SimKit root>/buttons/SimKit_InstallButtons.java.
Tick the buttons wanted (all by default), Install. STAR-CCM+ keeps 10 favourite-macro buttons per user; the installer
uses only free slots and slots already holding a SimKit button, so the user's own favourites are kept (unless
"Replace my own favourites too" is ticked). Play it again to update or remove the SimKit buttons. If the buttons do
not show at once, close and reopen STAR-CCM+. Two STAR-CCM+ settings, saved for that user and version in
  Windows  %LOCALAPPDATA%\Siemens\STAR-CCM+ <version>\config\settings.props
  Linux    ~/.star-<version>/config/settings.props
(keys MacroPlayFavoriteAction0..9 = "macro file ; icon file ; tooltip" = the 10 favourite macros), and the
SimKit toolbar itself: <same config folder>/Toolbars/SimKit/, one link file per button
(star-coremodule-actions-MacroPlayFavoriteAction<n>.shadow), as Toolbar > Customize writes when a favourite macro
is dragged onto a toolbar. In the STAR-CCM+ window both are set through STAR-CCM+ itself, so the toolbar appears at once.
The buttons point at THESE files on the share (<SimKit root>/buttons/...). Do not copy them elsewhere: each button
finds the root from its own location and always runs the current kit. No environment variable and no path to set.
Projects are not stored in the SimKit root: the first Save as new run of a sim asks the user for the project folder.
