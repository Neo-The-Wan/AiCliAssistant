package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.impl.*;
import com.intellij.openapi.application.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.vcs.*;

import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.function.*;

/**
 * Ensures {@code org.xutil.aicli.AskAiCliPopupGroup} stays at the bottom of target
 * IDE context menus even when other plugins loaded later also register with {@code anchor="last"}
 * or when a viewer embeds the target group inside a larger wrapper menu (such as Diff viewers'
 * {@code Diff.EditorPopupMenu} or {@code ConsoleActionsPostProcessor} wrappers), avoids showing a
 * duplicate entry inside Rider's {@code Tools} submenu when already present at the top level of
 * {@code SolutionExplorerPopupMenu}, and attaches the submenu to {@code ChangesBrowserBase} popups
 * (such as the {@code VcsChanges} branch-comparison tab) that do not declare an XML action group.
 */
public final class AskAiCliPopupPositioner {

  /**
   * Action group identifier registered in {@code plugin.xml}.
   */
  public static final String POPUP_GROUP_ID = "org.xutil.aicli.AskAiCliPopupGroup";

  /**
   * Submenu action group identifier registered in {@code plugin.xml}.
   */
  public static final String ASK_MENU_ID = "org.xutil.aicli.AskAiCliMenu";

  /**
   * Project View popup menu action group ID.
   */
  static final String PROJECT_VIEW_POPUP_MENU_ID = "ProjectViewPopupMenu";
  /**
   * Diff editor popup menu action group ID.
   */
  static final String DIFF_EDITOR_POPUP_MENU_ID = "Diff.EditorPopupMenu";
  /**
   * Rider Solution Explorer popup menu action group ID.
   */
  static final String SOLUTION_EXPLORER_POPUP_MENU_ID = "SolutionExplorerPopupMenu";
  /**
   * Rider Solution Explorer nested {@code Tools} popup group ID.
   */
  static final String SOLUTION_EXPLORER_TOOLS_MENU_ID = "SolutionExplorerPopupMenu.Tools";
  /**
   * VCS Changes tool window ID.
   */
  static final String VCS_CHANGES_TOOL_WINDOW_ID = "VcsChanges";
  /**
   * Action place identifier for dynamic VCS Changes tree popups.
   */
  static final String CHANGES_TREE_POPUP_PLACE = "ChangesTreePopup";

  /**
   * Ordered list of popup menu group IDs where {@link #POPUP_GROUP_ID} is kept at the bottom.
   */
  static final List<String> TARGET_POPUP_MENU_IDS = List.of(
      "EditorPopupMenu",
      DIFF_EDITOR_POPUP_MENU_ID,
      PROJECT_VIEW_POPUP_MENU_ID,
      "ChangesViewPopupMenu",
      "Git.Stage.Tree.Menu",
      "Vcs.Log.ChangesBrowser.Popup",
      "Vcs.Log.ContextMenu",
      SOLUTION_EXPLORER_POPUP_MENU_ID,
      "ConsoleView.PopupMenu",
      "TestTreePopupMenu",
      "Rider.UnitTesting.SessionPopup"
  );

  private enum PopupPlacement {
    REORDERED,
    ALREADY_CLEAN,
    NOT_FOUND
  }

  /**
   * Outcome of scanning a Swing subtree for {@code ChangesBrowserBase} popup groups.
   */
  enum ChangesBrowserAttachOutcome {
    /**
     * At least one discovered popup group was updated with {@link #POPUP_GROUP_ID}.
     */
    MODIFIED,
    /**
     * One or more popup groups were found, and all already had {@link #POPUP_GROUP_ID} cleanly anchored.
     */
    ALREADY_ATTACHED,
    /**
     * No {@code ChangesBrowserBase} popup group was found in the inspected component tree.
     */
    NONE_FOUND
  }

  private AskAiCliPopupPositioner() {
  }

  /**
   * Moves {@link #POPUP_GROUP_ID} to the end of each target popup menu group when present and not
   * already last, removing Rider's redundant {@code Tools} copy when {@code SolutionExplorerPopupMenu}
   * already exposes it at top level.
   */
  public static void ensureLastInPopupMenus() {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      return;
    }
    ActionManager actionManager = ActionManager.getInstance();
    if (actionManager == null) {
      return;
    }
    AnAction popupGroup = actionManager.getAction(POPUP_GROUP_ID);
    if (popupGroup == null) {
      return;
    }
    Function<AnAction, @Nullable String> idResolver = actionManager::getId;

    boolean skipProjectViewMenu = false;
    if (actionManager.getAction(PROJECT_VIEW_POPUP_MENU_ID) instanceof DefaultActionGroup projectViewMenu
        && actionManager.getAction(SOLUTION_EXPLORER_POPUP_MENU_ID) instanceof DefaultActionGroup solutionMenu
        && actionManager.getAction(SOLUTION_EXPLORER_TOOLS_MENU_ID) instanceof DefaultActionGroup solutionToolsMenu) {
      skipProjectViewMenu = deduplicateRiderToolsProjectView(
          projectViewMenu, solutionMenu, solutionToolsMenu, popupGroup, idResolver
      );
    }

    for (String menuId : TARGET_POPUP_MENU_IDS) {
      if (skipProjectViewMenu && PROJECT_VIEW_POPUP_MENU_ID.equals(menuId)) {
        continue;
      }
      if (actionManager.getAction(menuId) instanceof DefaultActionGroup menu) {
        moveToEnd(menu, popupGroup, POPUP_GROUP_ID, idResolver);
      }
    }
  }

  /**
   * Handles newly created popup menus by re-anchoring registered popups at the bottom, ensuring
   * dynamic {@code ChangesTreePopup} groups also expose {@link #POPUP_GROUP_ID}, and moving the
   * rendered {@link #ASK_MENU_ID} component to the very bottom of the {@link JPopupMenu} (including
   * a deferred EDT fallback when items are populated lazily after our listener runs).
   *
   * @param menu popup menu created by {@link ActionManager}
   */
  public static void onActionPopupMenuCreated(@NotNull ActionPopupMenu menu) {
    String place = menu.getPlace();
    if (ActionPlaces.MAIN_MENU.equals(place) || ActionPlaces.MAIN_TOOLBAR.equals(place)) {
      return;
    }
    ensureLastInPopupMenus();
    ActionManager actionManager = ActionManager.getInstance();
    if (CHANGES_TREE_POPUP_PLACE.equals(place)
        && menu.getActionGroup() instanceof DefaultActionGroup group
        && actionManager != null) {
      AnAction popupGroup = actionManager.getAction(POPUP_GROUP_ID);
      if (popupGroup != null) {
        ensureAskMenuInDynamicPopupGroup(group, popupGroup, POPUP_GROUP_ID, actionManager::getId);
      }
    }
    JPopupMenu popupComponent = menu.getComponent();
    if (popupComponent != null && actionManager != null) {
      AnAction askMenuAction = actionManager.getAction(ASK_MENU_ID);
      Function<AnAction, @Nullable String> idResolver = actionManager::getId;
      if (placePopupMenuAskMenuAtEnd(popupComponent, c -> isAskMenuComponent(c, askMenuAction, idResolver))
          == PopupPlacement.NOT_FOUND) {
        attachOneShotPopupReorderListener(popupComponent, actionManager);
      }
    }
  }

  private static void attachOneShotPopupReorderListener(
      @NotNull JPopupMenu popupMenu,
      @NotNull ActionManager actionManager
  ) {
    attachOneShotPopupReorderListener(popupMenu, () -> {
      AnAction askMenuAction = actionManager.getAction(ASK_MENU_ID);
      Function<AnAction, @Nullable String> idResolver = actionManager::getId;
      return c -> isAskMenuComponent(c, askMenuAction, idResolver);
    });
  }

  /**
   * Attaches a one-shot {@link PopupMenuListener} that repositions the {@code Ask AI CLI} submenu
   * when {@code popupMenu} becomes visible, deferring one EDT turn when items are populated lazily.
   *
   * @param popupMenu         Swing popup menu to observe
   * @param isAskMenuSupplier supplier resolving the predicate matching the {@code Ask AI CLI} item
   */
  static void attachOneShotPopupReorderListener(
      @NotNull JPopupMenu popupMenu,
      @NotNull Supplier<Predicate<Component>> isAskMenuSupplier
  ) {
    popupMenu.addPopupMenuListener(new PopupMenuListener() {
      @Override
      public void popupMenuWillBecomeVisible(PopupMenuEvent e) {
        popupMenu.removePopupMenuListener(this);
        Predicate<Component> isAskMenu = isAskMenuSupplier.get();
        if (placePopupMenuAskMenuAtEnd(popupMenu, isAskMenu) == PopupPlacement.NOT_FOUND) {
          // Swing notifies PopupMenuListeners in LIFO order, so ActionPopupMenuImpl may populate items after us.
          SwingUtilities.invokeLater(() -> {
            if (popupMenu.isShowing() && moveAskMenuToEnd(popupMenu, isAskMenu)) {
              popupMenu.pack();
            }
          });
        }
      }

      @Override
      public void popupMenuWillBecomeInvisible(PopupMenuEvent e) {
        popupMenu.removePopupMenuListener(this);
      }

      @Override
      public void popupMenuCanceled(PopupMenuEvent e) {
        popupMenu.removePopupMenuListener(this);
      }
    });
  }

  /**
   * Repositions the rendered {@code Ask AI CLI} submenu and a single preceding separator to the
   * bottom of {@code popupMenu} while collapsing redundant consecutive separators.
   *
   * @param popupMenu Swing popup menu component
   * @param isAskMenu predicate identifying the {@code Ask AI CLI} menu item
   * @return {@code true} if the popup order or separators were modified
   */
  static boolean moveAskMenuToEnd(
      @NotNull JPopupMenu popupMenu,
      @NotNull Predicate<Component> isAskMenu
  ) {
    return placePopupMenuAskMenuAtEnd(popupMenu, isAskMenu) == PopupPlacement.REORDERED;
  }

  private static @NotNull PopupPlacement placePopupMenuAskMenuAtEnd(
      @NotNull JPopupMenu popupMenu,
      @NotNull Predicate<Component> isAskMenu
  ) {
    Component[] components = popupMenu.getComponents();
    if (components.length == 0) {
      return PopupPlacement.NOT_FOUND;
    }

    int askIndex = -1;
    int askCount = 0;
    int lastVisibleIndex = -1;
    for (int i = 0; i < components.length; i++) {
      Component c = components[i];
      if (!c.isVisible()) {
        continue;
      }
      lastVisibleIndex = i;
      if (isAskMenu.test(c)) {
        askIndex = i;
        askCount++;
      }
    }
    if (askIndex < 0) {
      return PopupPlacement.NOT_FOUND;
    }

    int prevVisibleIndex = findPreviousVisibleIndex(components, askIndex);
    if (askCount == 1 && hasCleanTrailingPlacement(components, askIndex, lastVisibleIndex, prevVisibleIndex)) {
      return PopupPlacement.ALREADY_CLEAN;
    }

    Component askComponent = components[askIndex];
    Component detachedSeparator = (prevVisibleIndex >= 0 && isPlainSeparator(components[prevVisibleIndex]))
        ? components[prevVisibleIndex]
        : null;

    List<Component> cleaned = new ArrayList<>(components.length);
    boolean hasVisibleNonSeparator = false;
    boolean lastWasVisibleSeparator = false;

    for (int i = 0; i < components.length; i++) {
      Component c = components[i];
      if (i == askIndex || (c.isVisible() && isAskMenu.test(c))
          || (detachedSeparator != null && c == detachedSeparator)) {
        continue;
      }
      if (!c.isVisible()) {
        cleaned.add(c);
        continue;
      }
      if (isPlainSeparator(c)) {
        if (!hasVisibleNonSeparator || lastWasVisibleSeparator) {
          if (detachedSeparator == null) {
            detachedSeparator = c;
          }
          continue;
        }
        lastWasVisibleSeparator = true;
      } else {
        hasVisibleNonSeparator = true;
        lastWasVisibleSeparator = false;
      }
      cleaned.add(c);
    }

    if (lastWasVisibleSeparator) {
      for (int i = cleaned.size() - 1; i >= 0; i--) {
        Component c = cleaned.get(i);
        if (c.isVisible() && isPlainSeparator(c)) {
          cleaned.remove(i);
          if (detachedSeparator == null) {
            detachedSeparator = c;
          }
          break;
        }
      }
    }

    Component appliedSeparator = null;
    if (hasVisibleNonSeparator) {
      if (detachedSeparator == null) {
        detachedSeparator = new JPopupMenu.Separator();
      }
      cleaned.add(detachedSeparator);
      appliedSeparator = detachedSeparator;
    }
    cleaned.add(askComponent);

    applyPopupMenuOrder(popupMenu, components, cleaned, appliedSeparator);
    return PopupPlacement.REORDERED;
  }

  private static boolean isPlainSeparator(@NotNull Component component) {
    return component instanceof JSeparator
        && (!(component instanceof JComponent jc) || jc.getComponentCount() == 0);
  }

  private static boolean hasCleanTrailingPlacement(
      @NotNull Component[] components,
      int askIndex,
      int lastVisibleIndex,
      int prevVisibleIndex
  ) {
    if (askIndex != lastVisibleIndex) {
      return false;
    }
    if (prevVisibleIndex < 0) {
      return true;
    }
    if (!isPlainSeparator(components[prevVisibleIndex])) {
      return false;
    }
    boolean hasVisibleNonSeparatorBefore = false;
    boolean prevWasSeparator = false;
    for (int i = 0; i < prevVisibleIndex; i++) {
      Component c = components[i];
      if (!c.isVisible()) {
        continue;
      }
      if (isPlainSeparator(c)) {
        if (!hasVisibleNonSeparatorBefore || prevWasSeparator) {
          return false;
        }
        prevWasSeparator = true;
      } else {
        hasVisibleNonSeparatorBefore = true;
        prevWasSeparator = false;
      }
    }
    return hasVisibleNonSeparatorBefore && !prevWasSeparator;
  }

  private static int findPreviousVisibleIndex(@NotNull Component[] components, int beforeIndex) {
    for (int i = beforeIndex - 1; i >= 0; i--) {
      if (components[i].isVisible()) {
        return i;
      }
    }
    return -1;
  }

  private static void applyPopupMenuOrder(
      @NotNull JPopupMenu popupMenu,
      @NotNull Component[] originalComponents,
      @NotNull List<Component> orderedComponents,
      @Nullable Component separatorComponent
  ) {
    Set<Component> kept = Collections.newSetFromMap(new IdentityHashMap<>());
    kept.addAll(orderedComponents);
    for (Component original : originalComponents) {
      if (!kept.contains(original)) {
        popupMenu.remove(original);
      }
    }
    if (separatorComponent != null && kept.contains(separatorComponent) && separatorComponent.getParent() != popupMenu) {
      popupMenu.add(separatorComponent);
    }
    for (int i = 0; i < orderedComponents.size(); i++) {
      Component target = orderedComponents.get(i);
      if (popupMenu.getComponent(i) != target) {
        popupMenu.setComponentZOrder(target, i);
      }
    }
    popupMenu.invalidate();
    popupMenu.revalidate();
  }

  private static boolean isAskMenuComponent(
      @NotNull Component component,
      @Nullable AnAction askMenuAction,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    if (!(component instanceof ActionMenu actionMenu)) {
      return false;
    }
    AnAction action = unwrapAction(actionMenu.getAnAction());
    if (action == null) {
      return false;
    }
    if (askMenuAction != null && (action == askMenuAction || askMenuAction.equals(action))) {
      return true;
    }
    if (action instanceof ActionStubBase stub) {
      return ASK_MENU_ID.equals(stub.getId());
    }
    return ASK_MENU_ID.equals(idResolver.apply(action));
  }

  private static @Nullable AnAction unwrapAction(@Nullable AnAction action) {
    AnAction current = action;
    Set<AnAction> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    while (current instanceof ActionGroupWrapper wrapper && visited.add(current)) {
      current = wrapper.getDelegate();
    }
    return current;
  }

  /**
   * Traverses the Swing subtree rooted at {@code root} and attaches {@link #POPUP_GROUP_ID} to
   * every {@code ChangesBrowserBase} popup group that does not already expose it.
   *
   * @param root root Swing component (such as a {@code VcsChanges} tab or branch-compare dialog)
   * @return {@code true} if at least one popup group was updated
   */
  public static boolean attachToChangesBrowsersInTree(@Nullable Component root) {
    return attachToChangesBrowsersInTreeWithOutcome(root) == ChangesBrowserAttachOutcome.MODIFIED;
  }

  /**
   * Scans the Swing subtree rooted at {@code root} and reports whether any {@code ChangesBrowserBase}
   * popup group was modified, already attached, or absent.
   *
   * @param root root Swing component, or {@code null}
   * @return attachment scan outcome
   */
  static @NotNull ChangesBrowserAttachOutcome attachToChangesBrowsersInTreeWithOutcome(@Nullable Component root) {
    if (root == null) {
      return ChangesBrowserAttachOutcome.NONE_FOUND;
    }
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      return ChangesBrowserAttachOutcome.NONE_FOUND;
    }
    ActionManager actionManager = ActionManager.getInstance();
    if (actionManager == null) {
      return ChangesBrowserAttachOutcome.NONE_FOUND;
    }
    AnAction popupGroup = actionManager.getAction(POPUP_GROUP_ID);
    if (popupGroup == null) {
      return ChangesBrowserAttachOutcome.NONE_FOUND;
    }
    return attachToChangesBrowsersInTreeWithOutcome(
        root,
        popupGroup,
        POPUP_GROUP_ID,
        actionManager::getId,
        AskAiCliPopupPositioner::resolveChangesBrowserPopupGroup
    );
  }

  /**
   * Traverses the Swing subtree rooted at {@code root} using {@code popupGroupResolver} and
   * attaches {@code popupGroup} once to every resolved dynamic popup group.
   *
   * @param root               root Swing component, or {@code null}
   * @param popupGroup         resolved popup group action
   * @param popupGroupId       popup group ID
   * @param idResolver         function mapping actions to registered IDs
   * @param popupGroupResolver extractor resolving the backing {@link DefaultActionGroup} for a component
   * @return {@code true} if at least one popup group was updated
   */
  static boolean attachToChangesBrowsersInTree(
      @Nullable Component root,
      @NotNull AnAction popupGroup,
      @NotNull String popupGroupId,
      @NotNull Function<AnAction, @Nullable String> idResolver,
      @NotNull Function<Component, @Nullable DefaultActionGroup> popupGroupResolver
  ) {
    return attachToChangesBrowsersInTreeWithOutcome(root, popupGroup, popupGroupId, idResolver, popupGroupResolver)
        == ChangesBrowserAttachOutcome.MODIFIED;
  }

  /**
   * Traverses the Swing subtree rooted at {@code root} using {@code popupGroupResolver}, attaches
   * {@code popupGroup} once to every resolved dynamic popup group, and returns whether any browser
   * was modified, already attached, or absent.
   *
   * @param root               root Swing component, or {@code null}
   * @param popupGroup         resolved popup group action
   * @param popupGroupId       popup group ID
   * @param idResolver         function mapping actions to registered IDs
   * @param popupGroupResolver extractor resolving the backing {@link DefaultActionGroup} for a component
   * @return attachment scan outcome
   */
  static @NotNull ChangesBrowserAttachOutcome attachToChangesBrowsersInTreeWithOutcome(
      @Nullable Component root,
      @NotNull AnAction popupGroup,
      @NotNull String popupGroupId,
      @NotNull Function<AnAction, @Nullable String> idResolver,
      @NotNull Function<Component, @Nullable DefaultActionGroup> popupGroupResolver
  ) {
    if (root == null) {
      return ChangesBrowserAttachOutcome.NONE_FOUND;
    }
    boolean foundBrowser = false;
    boolean updated = false;
    Deque<Component> queue = new ArrayDeque<>();
    queue.add(root);
    while (!queue.isEmpty()) {
      Component current = queue.poll();
      DefaultActionGroup browserPopupGroup = popupGroupResolver.apply(current);
      if (browserPopupGroup != null) {
        foundBrowser = true;
        if (ensureAskMenuInDynamicPopupGroup(browserPopupGroup, popupGroup, popupGroupId, idResolver)) {
          updated = true;
        }
      }
      if (current instanceof Container container) {
        for (Component child : container.getComponents()) {
          if (child != null) {
            queue.add(child);
          }
        }
      }
    }
    if (updated) {
      return ChangesBrowserAttachOutcome.MODIFIED;
    }
    return foundBrowser ? ChangesBrowserAttachOutcome.ALREADY_ATTACHED : ChangesBrowserAttachOutcome.NONE_FOUND;
  }

  /**
   * Ensures a dynamically created {@code ChangesTreePopup} or {@code ChangesBrowserBase} popup group
   * exposes {@link #POPUP_GROUP_ID} once at the end without duplicating nested registrations.
   *
   * @param menu         target popup action group
   * @param popupGroup   resolved {@link #POPUP_GROUP_ID} action
   * @param popupGroupId action group ID
   * @param idResolver   function mapping actions to registered IDs
   * @return {@code true} if {@code menu} was modified
   */
  static boolean ensureAskMenuInDynamicPopupGroup(
      @NotNull DefaultActionGroup menu,
      @NotNull AnAction popupGroup,
      @NotNull String popupGroupId,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    if (containsTarget(menu, popupGroup, popupGroupId, idResolver)) {
      return moveToEnd(menu, popupGroup, popupGroupId, idResolver);
    }
    Set<ActionGroup> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    visited.add(menu);
    if (containsTargetRecursively(menu, popupGroup, popupGroupId, idResolver, visited)) {
      return false;
    }
    menu.addAction(popupGroup, Constraints.LAST, idResolver);
    return true;
  }

  private static @Nullable DefaultActionGroup resolveChangesBrowserPopupGroup(@NotNull Component component) {
    VcsPlatformBridge vcs = VcsPlatformBridge.getInstance();
    return vcs != null ? vcs.resolveChangesBrowserPopupGroup(component) : null;
  }

  private static boolean containsTargetRecursively(
      @NotNull DefaultActionGroup group,
      @NotNull AnAction target,
      @NotNull String targetId,
      @NotNull Function<AnAction, @Nullable String> idResolver,
      @NotNull Set<ActionGroup> visited
  ) {
    for (AnAction child : group.getChildActionsOrStubs()) {
      if (matchesTarget(child, target, targetId, idResolver)) {
        return true;
      }
      if (child instanceof DefaultActionGroup nested && visited.add(nested)
          && containsTargetRecursively(nested, target, targetId, idResolver, visited)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Removes {@link #POPUP_GROUP_ID} from {@code ProjectViewPopupMenu} when Rider embeds it inside
   * {@code SolutionExplorerPopupMenu.Tools} and {@code SolutionExplorerPopupMenu} already exposes
   * the group at top level.
   *
   * @param projectViewMenu   {@code ProjectViewPopupMenu} group
   * @param solutionMenu      {@code SolutionExplorerPopupMenu} group
   * @param solutionToolsMenu {@code SolutionExplorerPopupMenu.Tools} group
   * @param popupGroup        resolved {@link #POPUP_GROUP_ID} action
   * @param idResolver        function mapping actions to registered IDs
   * @return {@code true} if Rider deduplication applies
   */
  static boolean deduplicateRiderToolsProjectView(
      @NotNull DefaultActionGroup projectViewMenu,
      @NotNull DefaultActionGroup solutionMenu,
      @NotNull DefaultActionGroup solutionToolsMenu,
      @NotNull AnAction popupGroup,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    if (!containsTarget(solutionMenu, popupGroup, POPUP_GROUP_ID, idResolver)
        || !containsTarget(solutionToolsMenu, projectViewMenu, PROJECT_VIEW_POPUP_MENU_ID, idResolver)) {
      return false;
    }
    for (AnAction child : projectViewMenu.getChildActionsOrStubs()) {
      if (matchesTarget(child, popupGroup, POPUP_GROUP_ID, idResolver)) {
        projectViewMenu.remove(child, POPUP_GROUP_ID);
      }
    }
    return true;
  }

  /**
   * Moves {@code popupGroup} to the last slot of {@code menu} when present and not already last.
   *
   * @param menu         target action group
   * @param popupGroup   resolved group action
   * @param popupGroupId group ID
   * @param idResolver   function mapping actions to registered IDs
   * @return {@code true} if {@code menu} was reordered
   */
  static boolean moveToEnd(
      @NotNull DefaultActionGroup menu,
      @NotNull AnAction popupGroup,
      @NotNull String popupGroupId,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    AnAction[] children = menu.getChildActionsOrStubs();
    int matchCount = 0;
    for (AnAction child : children) {
      if (matchesTarget(child, popupGroup, popupGroupId, idResolver)) {
        matchCount++;
      }
    }
    if (matchCount == 0) {
      return false;
    }
    if (matchCount == 1 && matchesTarget(children[children.length - 1], popupGroup, popupGroupId, idResolver)) {
      return false;
    }
    for (AnAction child : children) {
      if (matchesTarget(child, popupGroup, popupGroupId, idResolver)) {
        menu.remove(child, popupGroupId);
      }
    }
    menu.addAction(popupGroup, Constraints.LAST, idResolver);
    return true;
  }

  private static boolean containsTarget(
      @NotNull DefaultActionGroup group,
      @NotNull AnAction target,
      @NotNull String targetId,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    return containsTarget(group.getChildActionsOrStubs(), target, targetId, idResolver);
  }

  private static boolean containsTarget(
      @NotNull AnAction[] children,
      @NotNull AnAction target,
      @NotNull String targetId,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    for (AnAction child : children) {
      if (matchesTarget(child, target, targetId, idResolver)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesTarget(
      @Nullable AnAction candidate,
      @NotNull AnAction target,
      @NotNull String targetId,
      @NotNull Function<AnAction, @Nullable String> idResolver
  ) {
    if (candidate == null) {
      return false;
    }
    if (candidate == target || target.equals(candidate)) {
      return true;
    }
    if (candidate instanceof ActionStubBase stub) {
      return targetId.equals(stub.getId());
    }
    return targetId.equals(idResolver.apply(candidate));
  }
}
