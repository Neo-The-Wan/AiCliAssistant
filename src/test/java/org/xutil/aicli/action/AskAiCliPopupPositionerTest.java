package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import org.junit.jupiter.api.*;

import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.util.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AskAiCliPopupPositioner}.
 */
class AskAiCliPopupPositionerTest {

  /**
   * Verifies tree traversal locates nested changes browsers and reads declared fields.
   */
  @Test
  void attachToChangesBrowsersInTreeFindsNestedBrowserAndReadsDeclaredField() {
    DefaultActionGroup askGroup = new DefaultActionGroup();
    AnAction showDiff = new EmptyAction();
    Map<AnAction, String> ids = new IdentityHashMap<>();
    ids.put(askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID);
    ids.put(showDiff, "Diff.ShowStandaloneDiff");

    StubChangesBrowserBase browser = new StubChangesBrowserSub(showDiff, ids::get);
    JPanel diffPanel = new JPanel(new BorderLayout());
    diffPanel.add(browser, BorderLayout.CENTER);
    JPanel loadingPanel = new JPanel(new BorderLayout());
    loadingPanel.add(diffPanel, BorderLayout.CENTER);

    boolean updated = AskAiCliPopupPositioner.attachToChangesBrowsersInTree(
        loadingPanel,
        askGroup,
        AskAiCliPopupPositioner.POPUP_GROUP_ID,
        ids::get,
        comp -> comp instanceof StubChangesBrowserBase stub ? stub.myPopupMenuGroup : null
    );
    assertTrue(updated);
    assertArrayEquals(new AnAction[]{showDiff, askGroup}, browser.myPopupMenuGroup.getChildActionsOrStubs());

    // Second pass is a no-op.
    assertFalse(AskAiCliPopupPositioner.attachToChangesBrowsersInTree(
        loadingPanel,
        askGroup,
        AskAiCliPopupPositioner.POPUP_GROUP_ID,
        ids::get,
        comp -> comp instanceof StubChangesBrowserBase stub ? stub.myPopupMenuGroup : null
    ));

    // Outcome distinguishes already-attached tabs from trees with no browser constructed yet.
    assertEquals(
        AskAiCliPopupPositioner.ChangesBrowserAttachOutcome.ALREADY_ATTACHED,
        AskAiCliPopupPositioner.attachToChangesBrowsersInTreeWithOutcome(
            loadingPanel,
            askGroup,
            AskAiCliPopupPositioner.POPUP_GROUP_ID,
            ids::get,
            comp -> comp instanceof StubChangesBrowserBase stub ? stub.myPopupMenuGroup : null
        )
    );
    assertEquals(
        AskAiCliPopupPositioner.ChangesBrowserAttachOutcome.NONE_FOUND,
        AskAiCliPopupPositioner.attachToChangesBrowsersInTreeWithOutcome(
            new JPanel(),
            askGroup,
            AskAiCliPopupPositioner.POPUP_GROUP_ID,
            ids::get,
            comp -> comp instanceof StubChangesBrowserBase stub ? stub.myPopupMenuGroup : null
        )
    );
  }

  /**
   * Verifies Rider tools project view deduplication only removes the copy when embedded in Rider.
   */
  @Test
  void deduplicateRiderToolsProjectViewRemovesToolsCopyOnlyWhenEmbeddedInRider() {
    DefaultActionGroup askGroup = new DefaultActionGroup();
    DefaultActionGroup projectViewMenu = new DefaultActionGroup();
    DefaultActionGroup solutionToolsMenu = new DefaultActionGroup();
    DefaultActionGroup solutionMenu = new DefaultActionGroup();
    AnAction other = new EmptyAction();

    Map<AnAction, String> ids = new IdentityHashMap<>();
    ids.put(askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID);
    ids.put(projectViewMenu, AskAiCliPopupPositioner.PROJECT_VIEW_POPUP_MENU_ID);
    ids.put(solutionToolsMenu, AskAiCliPopupPositioner.SOLUTION_EXPLORER_TOOLS_MENU_ID);
    ids.put(solutionMenu, AskAiCliPopupPositioner.SOLUTION_EXPLORER_POPUP_MENU_ID);
    ids.put(other, "OtherAction");

    projectViewMenu.addAction(other, Constraints.LAST, ids::get);
    projectViewMenu.addAction(askGroup, Constraints.LAST, ids::get);

    // Without ProjectViewPopupMenu nested in SolutionExplorerPopupMenu.Tools, nothing is removed.
    solutionMenu.addAction(askGroup, Constraints.LAST, ids::get);
    assertFalse(AskAiCliPopupPositioner.deduplicateRiderToolsProjectView(
        projectViewMenu, solutionMenu, solutionToolsMenu, askGroup, ids::get
    ));
    assertArrayEquals(new AnAction[]{other, askGroup}, projectViewMenu.getChildActionsOrStubs());

    // Once nested under Tools, the duplicate in ProjectViewPopupMenu is removed.
    solutionToolsMenu.addAction(projectViewMenu, Constraints.LAST, ids::get);
    assertTrue(AskAiCliPopupPositioner.deduplicateRiderToolsProjectView(
        projectViewMenu, solutionMenu, solutionToolsMenu, askGroup, ids::get
    ));
    assertArrayEquals(new AnAction[]{other}, projectViewMenu.getChildActionsOrStubs());
  }

  /**
   * Verifies dynamic popup groups avoid nested duplicates and preserve the last ask menu.
   */
  @Test
  void ensureAskMenuInDynamicPopupGroupAvoidsNestedDuplicatesAndKeepsLast() {
    DefaultActionGroup askGroup = new DefaultActionGroup();
    AnAction showDiff = new EmptyAction();
    AnAction getVersion = new EmptyAction();

    Map<AnAction, String> ids = new IdentityHashMap<>();
    ids.put(askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID);
    ids.put(showDiff, "Diff.ShowStandaloneDiff");
    ids.put(getVersion, "Vcs.GetVersion");

    // Case 1: CompareBranchesDiffPanel$MyChangesBrowser style menu (no XML group at all).
    DefaultActionGroup plainBrowserMenu = new DefaultActionGroup();
    plainBrowserMenu.addAction(showDiff, Constraints.LAST, ids::get);
    plainBrowserMenu.addAction(getVersion, Constraints.LAST, ids::get);

    assertTrue(AskAiCliPopupPositioner.ensureAskMenuInDynamicPopupGroup(
        plainBrowserMenu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));
    assertArrayEquals(new AnAction[]{showDiff, getVersion, askGroup}, plainBrowserMenu.getChildActionsOrStubs());

    // Idempotent when already last.
    assertFalse(AskAiCliPopupPositioner.ensureAskMenuInDynamicPopupGroup(
        plainBrowserMenu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));

    // Case 2: VcsLogChangesBrowser style menu where askGroup is already nested inside Vcs.Log.ChangesBrowser.Popup.
    DefaultActionGroup nestedGroup = new DefaultActionGroup();
    nestedGroup.addAction(askGroup, Constraints.LAST, ids::get);
    DefaultActionGroup logBrowserMenu = new DefaultActionGroup();
    logBrowserMenu.addAction(showDiff, Constraints.LAST, ids::get);
    logBrowserMenu.addAction(nestedGroup, Constraints.LAST, ids::get);

    assertFalse(AskAiCliPopupPositioner.ensureAskMenuInDynamicPopupGroup(
        logBrowserMenu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));
    assertArrayEquals(new AnAction[]{showDiff, nestedGroup}, logBrowserMenu.getChildActionsOrStubs());
  }

  /**
   * Verifies menus without the target group are left unchanged when moving items to the end.
   */
  @Test
  void moveToEndIgnoresMenusWithoutTargetGroup() {
    DefaultActionGroup menu = new DefaultActionGroup();
    AnAction other = new EmptyAction();
    DefaultActionGroup askGroup = new DefaultActionGroup();

    Map<AnAction, String> ids = new IdentityHashMap<>();
    ids.put(other, "OtherAction");
    ids.put(askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID);

    menu.addAction(other, Constraints.LAST, ids::get);

    assertFalse(AskAiCliPopupPositioner.moveToEnd(
        menu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));
    assertArrayEquals(new AnAction[]{other}, menu.getChildActionsOrStubs());
    assertTrue(AskAiCliPopupPositioner.TARGET_POPUP_MENU_IDS.containsAll(
        List.of(
            "EditorPopupMenu",
            "Diff.EditorPopupMenu",
            "ProjectViewPopupMenu",
            "ChangesViewPopupMenu",
            "Git.Stage.Tree.Menu",
            "Vcs.Log.ChangesBrowser.Popup",
            "Vcs.Log.ContextMenu",
            "SolutionExplorerPopupMenu",
            "ConsoleView.PopupMenu",
            "TestTreePopupMenu",
            "Rider.UnitTesting.SessionPopup"
        )
    ));
  }

  /**
   * Verifies popup groups are repositioned after later tail items.
   */
  @Test
  void moveToEndRepositionsPopupGroupAfterLaterLastItems() {
    DefaultActionGroup menu = new DefaultActionGroup();
    AnAction first = new EmptyAction();
    DefaultActionGroup askGroup = new DefaultActionGroup();
    AnAction laterPluginAction = new EmptyAction();

    Map<AnAction, String> ids = new IdentityHashMap<>();
    ids.put(first, "FirstAction");
    ids.put(askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID);
    ids.put(laterPluginAction, "LaterPluginAction");

    menu.addAction(first, Constraints.LAST, ids::get);
    menu.addAction(askGroup, Constraints.LAST, ids::get);
    menu.addAction(laterPluginAction, Constraints.LAST, ids::get);

    assertTrue(AskAiCliPopupPositioner.moveToEnd(
        menu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));
    assertArrayEquals(new AnAction[]{first, laterPluginAction, askGroup}, menu.getChildActionsOrStubs());

    assertFalse(AskAiCliPopupPositioner.moveToEnd(
        menu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));

    // Duplicate entries sharing the same group ID are collapsed even when one copy is already at the end.
    DefaultActionGroup dupMenu = new DefaultActionGroup();
    DefaultActionGroup askGroupCopy = new DefaultActionGroup();
    ids.put(askGroupCopy, AskAiCliPopupPositioner.POPUP_GROUP_ID);
    dupMenu.addAction(askGroupCopy, Constraints.LAST, ids::get);
    dupMenu.addAction(first, Constraints.LAST, ids::get);
    dupMenu.addAction(askGroup, Constraints.LAST, ids::get);
    assertTrue(AskAiCliPopupPositioner.moveToEnd(
        dupMenu, askGroup, AskAiCliPopupPositioner.POPUP_GROUP_ID, ids::get
    ));
    assertArrayEquals(new AnAction[]{first, askGroup}, dupMenu.getChildActionsOrStubs());
  }

  /**
   * Verifies moving the ask menu to the end places submenu and separator past wrapper actions.
   */
  @Test
  void moveAskMenuToEndMovesSubmenuAndSeparatorPastWrapperActions() {
    JPopupMenu popup = new JPopupMenu();
    JMenuItem compare = new JMenuItem("Compare with Clipboard");
    JPopupMenu.Separator askSep = new JPopupMenu.Separator();
    JMenu askMenu = new JMenu("Ask AI CLI");
    JPopupMenu.Separator diffSep = new JPopupMenu.Separator();
    JMenuItem collapse = new JMenuItem("Collapse Unchanged Fragments");
    JMenuItem settings = new JMenuItem("Settings");

    popup.add(compare);
    popup.add(askSep);
    popup.add(askMenu);
    popup.add(diffSep);
    popup.add(collapse);
    popup.add(settings);

    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(popup, c -> c == askMenu));
    assertArrayEquals(
        new Component[]{compare, diffSep, collapse, settings, askSep, askMenu},
        popup.getComponents()
    );

    // Second pass is a no-op once already at the bottom below a separator.
    assertFalse(AskAiCliPopupPositioner.moveAskMenuToEnd(popup, c -> c == askMenu));
  }

  /**
   * Verifies moving the ask menu handles leading or unseparated items and ignores absent or hidden ones.
   */
  @Test
  void moveAskMenuToEndHandlesLeadingOrUnseparatedItemsAndIgnoresAbsentOrHidden() {
    // Case 1: Ask menu at index 0 followed by a separator and an item.
    JPopupMenu leadingPopup = new JPopupMenu();
    JMenu askLeading = new JMenu("Ask AI CLI");
    JPopupMenu.Separator sep = new JPopupMenu.Separator();
    JMenuItem item = new JMenuItem("Other");
    leadingPopup.add(askLeading);
    leadingPopup.add(sep);
    leadingPopup.add(item);

    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(leadingPopup, c -> c == askLeading));
    assertArrayEquals(new Component[]{item, sep, askLeading}, leadingPopup.getComponents());

    // Case 2: Ask menu at index 0 with no separators anywhere gets a fresh separator.
    JPopupMenu noSepPopup = new JPopupMenu();
    JMenu askNoSep = new JMenu("Ask AI CLI");
    JMenuItem otherNoSep = new JMenuItem("Other");
    noSepPopup.add(askNoSep);
    noSepPopup.add(otherNoSep);

    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(noSepPopup, c -> c == askNoSep));
    Component[] result = noSepPopup.getComponents();
    assertEquals(3, result.length);
    assertSame(otherNoSep, result[0]);
    assertInstanceOf(JSeparator.class, result[1]);
    assertSame(askNoSep, result[2]);

    // Case 3: Absent or hidden Ask menu leaves popup unchanged.
    JPopupMenu hiddenPopup = new JPopupMenu();
    JMenu askHidden = new JMenu("Ask AI CLI");
    askHidden.setVisible(false);
    JMenuItem visibleItem = new JMenuItem("Visible");
    hiddenPopup.add(askHidden);
    hiddenPopup.add(visibleItem);

    assertFalse(AskAiCliPopupPositioner.moveAskMenuToEnd(hiddenPopup, c -> c == askHidden));
    assertArrayEquals(new Component[]{askHidden, visibleItem}, hiddenPopup.getComponents());

    // Case 4: Sole leading separator with no other visible items must be removed (never re-added at the end).
    JPopupMenu soleSepPopup = new JPopupMenu();
    JPopupMenu.Separator soleSep = new JPopupMenu.Separator();
    JMenu askSole = new JMenu("Ask AI CLI");
    soleSepPopup.add(soleSep);
    soleSepPopup.add(askSole);
    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(soleSepPopup, c -> c == askSole));
    assertArrayEquals(new Component[]{askSole}, soleSepPopup.getComponents());

    // Case 5: Consecutive separators preceding an already-last Ask menu must collapse to a single separator.
    JPopupMenu dupSepPopup = new JPopupMenu();
    JMenuItem baseItem = new JMenuItem("Other");
    JPopupMenu.Separator sepA = new JPopupMenu.Separator();
    JPopupMenu.Separator sepB = new JPopupMenu.Separator();
    JMenu askDup = new JMenu("Ask AI CLI");
    dupSepPopup.add(baseItem);
    dupSepPopup.add(sepA);
    dupSepPopup.add(sepB);
    dupSepPopup.add(askDup);
    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(dupSepPopup, c -> c == askDup));
    assertArrayEquals(new Component[]{baseItem, sepB, askDup}, dupSepPopup.getComponents());

    // Case 6: Duplicate Ask menus collapse to the single trailing instance without leaving copies behind.
    JPopupMenu dupAskPopup = new JPopupMenu();
    JMenu askFirst = new JMenu("Ask AI CLI");
    JMenuItem midItem = new JMenuItem("Other");
    JMenu askSecond = new JMenu("Ask AI CLI");
    dupAskPopup.add(askFirst);
    dupAskPopup.add(midItem);
    dupAskPopup.add(askSecond);
    assertTrue(AskAiCliPopupPositioner.moveAskMenuToEnd(dupAskPopup, c -> c == askFirst || c == askSecond));
    Component[] deduped = dupAskPopup.getComponents();
    assertEquals(3, deduped.length);
    assertSame(midItem, deduped[0]);
    assertInstanceOf(JSeparator.class, deduped[1]);
    assertSame(askSecond, deduped[2]);
  }

  /**
   * Verifies the deferred one-shot popup listener still reorders {@code Ask AI CLI} to the end
   * when items are appended lazily to a popup that already contains another component.
   *
   * @throws Exception if waiting for the EDT flush fails
   */
  @Test
  void deferredPopupReorderHandlesPrePopulatedPopup() throws Exception {
    JMenu askMenu = new JMenu("Ask AI CLI");
    JMenuItem preExisting = new JMenuItem("Pre-existing");
    JMenuItem laterItem = new JMenuItem("Later");
    JPopupMenu popup = new JPopupMenu() {
      @Override
      public boolean isShowing() {
        return true;
      }

      @Override
      public void pack() {
      }
    };
    popup.add(preExisting);

    AskAiCliPopupPositioner.attachOneShotPopupReorderListener(popup, () -> c -> c == askMenu);
    PopupMenuEvent event = new PopupMenuEvent(popup);
    for (PopupMenuListener listener : popup.getPopupMenuListeners()) {
      listener.popupMenuWillBecomeVisible(event);
    }
    // Simulate ActionPopupMenuImpl populating Ask AI CLI and a trailing item after our listener ran.
    popup.add(askMenu);
    popup.add(laterItem);

    SwingUtilities.invokeAndWait(() -> {
    });

    Component[] components = popup.getComponents();
    assertSame(askMenu, components[components.length - 1]);
    assertInstanceOf(JSeparator.class, components[components.length - 2]);
  }

  private static class StubChangesBrowserBase extends JPanel {
    private final DefaultActionGroup myPopupMenuGroup = new DefaultActionGroup();

    StubChangesBrowserBase(AnAction initialAction, java.util.function.Function<AnAction, String> idResolver) {
      myPopupMenuGroup.addAction(initialAction, Constraints.LAST, idResolver);
    }
  }

  private static final class StubChangesBrowserSub extends StubChangesBrowserBase {
    StubChangesBrowserSub(AnAction initialAction, java.util.function.Function<AnAction, String> idResolver) {
      super(initialAction, idResolver);
    }
  }
}
