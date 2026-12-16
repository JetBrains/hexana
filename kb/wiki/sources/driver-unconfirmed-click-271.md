# IDE 271.5169 fails Driver clicks it cannot confirm (2026-12-14)

**Symptom.** UI Driver Tests on IU-271.5169 (all OSes) fail `ElfCorpusObservationsTest.observeDisassemblyInstructions`
("Expected 3 complete drill results, got 0 … InvocationTargetException") and
`HexanaWasmAttachDriverTest.attachesToNodeJsInspectorAndDetachesOnStop` ("Timed out waiting for Attach to Process to
list process …"). The last green run was on IU-271.1866. Both tests pass locally on IU-262.8665.258 and IU-271.3293
with the same plugin, so the break is in the IDE between 271.3293 and 271.5169, not in the Hexana attach merge.

**Cause (ELF test).** intellij-community `0e400eb79b` (2026-12-09, AT-5355, "fail a driver click that the robot cannot
confirm") makes `SmoothRobot.doClick` verify each click with `ClickObservation` and throw when unconfirmed. The drill's
`field.click()` on the Compose search placeholder node (`ComposeSemanticsNodeWrapper`, bounds 0×0, `window=none`) is
reported as "No matching press reached the IDE event queue … Last event of each type: none": no press/release reached
the IDE at all. Earlier IDEs only warned, and the drill does not assert navigation, so a lost click went unnoticed.
The check is IDE-side and can be turned off with `-Ddriver.robot.fail.on.unconfirmed.click=false`.
`UiComponent.setFocus()` on that Compose node is not an alternative: it fails with "Error on remote driver call".

**Fix (ELF test).** The search drill is best-effort: an unconfirmed click is recorded as
`ui drill (non-fatal): …` in the result's `errors` (and the JSON), and the screenshot is still taken. The test
still requires the probe data and a screenshot for every target. Revisit if AT-5355 learns to confirm Compose clicks.

**Attach test.** Intermittent on some configurations (IU-271.5287, macOS): the diagnostics showed
"0 table(s) …, 0 list(s)", so the dialog never opened. The screenshot had Finder in the menu bar (the IDE was not the
active app) and the Hexana What's New page in the editor. `Driver.invokeAction(id, component = null)` lets
`ActionManager.tryToExecute` take the data context from the focus owner; with no focus owner there is no project, and
Attach to Process silently does nothing. `attachToProcess` now invokes the action with the IDE frame as its component,
brings the frame to front (best-effort), and re-invokes when neither dialog nor popup appears within 15 s.
In CLion the process has several debuggers and the default "Attach with …" button may name a native one;
`attachFromDialog` then runs Hexana's `AttachDebuggerAction` from `JBOptionButton.getOptions()` on the EDT (it attaches
and closes the dialog). Driver's Invoker resolves methods on the `@Remote` class (`javax.swing.Action`) with
`setAccessible(true)`, so the dialog's private inner action classes are callable.
On Windows (IU-271.x) the dialog listed and selected `node` with Hexana's button, but the search stayed empty: the
helper never matched the row by the started pid. Suspected cause: a `node` launcher wrapper from the agent's PATH
(not in this repo), whose child is the listening process. The helper now matches the row by `127.0.0.1:<port>` in the
command line (pid only breaks ties).
On a macOS agent (IU-271.5426) the row was found and selected, but the dialog stayed open with an empty search: Finder
was the active app, so the typed filter and Enter were lost. The helper no longer types into the dialog at all; it
presses the attach button with a remote `AbstractButton.doClick()` on the EDT. Rule: in modal dialogs on CI, drive Swing
state through remote calls, not Robot keys or clicks.

**Running UI tests locally.** Robot input goes to the real desktop. A local run while someone works on the machine
loses keystrokes (seen: Attach dialog search left empty, Enter lost) and can type into other apps. The
`HEXANA_CAPTURE_IDE_HOME` hook expects a directory that holds a single `.app` plus `jbr/bin/java`; never modify files
inside a signed `.app` (Gatekeeper then reports it as damaged and caches that verdict for the path).

Related: [[entities/wasm-debugger-attach]], [[entities/ui-driver-remote-classloaders]].
