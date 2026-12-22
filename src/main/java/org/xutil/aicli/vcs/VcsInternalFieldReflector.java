package org.xutil.aicli.vcs;

import com.intellij.dvcs.branch.*;
import com.intellij.dvcs.ui.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.vcs.changes.ui.*;
import org.jetbrains.annotations.*;

import java.lang.reflect.*;

/**
 * Isolates reflective field access for the two internal JetBrains VCS UI gaps lacking public APIs:
 * {@code ChangesBrowserBase.myPopupMenuGroup} and {@code CompareBranchesDiffPanel}'s branch/settings
 * fields.
 */
public final class VcsInternalFieldReflector {

  private static final Logger LOG = Logger.getInstance(VcsInternalFieldReflector.class);

  private static final class ChangesBrowserFields {
    static final @Nullable Field POPUP_MENU_GROUP =
        resolveTypedFieldInHierarchy(ChangesBrowserBase.class, "myPopupMenuGroup", DefaultActionGroup.class);
  }

  private static final class CompareBranchesFields {
    static final @Nullable Field BRANCH_NAME =
        resolveTypedFieldInHierarchy(CompareBranchesDiffPanel.class, "myBranchName", String.class);
    static final @Nullable Field CURRENT_BRANCH_NAME =
        resolveTypedFieldInHierarchy(CompareBranchesDiffPanel.class, "myCurrentBranchName", String.class);
    static final @Nullable Field VCS_SETTINGS =
        resolveTypedFieldInHierarchy(CompareBranchesDiffPanel.class, "myVcsSettings", DvcsCompareSettings.class);
  }

  private VcsInternalFieldReflector() {
  }

  /**
   * Resolves the internal {@code myPopupMenuGroup} action group from a {@link ChangesBrowserBase}.
   *
   * @param browser target changes browser component
   * @return backing popup {@link DefaultActionGroup}, or {@code null} if unavailable
   */
  static @Nullable DefaultActionGroup resolveChangesBrowserPopupGroup(@NotNull ChangesBrowserBase browser) {
    Object value = readField(ChangesBrowserFields.POPUP_MENU_GROUP, browser);
    return value instanceof DefaultActionGroup group ? group : null;
  }

  /**
   * Extracts the branch comparison range from a {@link CompareBranchesDiffPanel}.
   *
   * @param panel branch comparison diff panel
   * @return formatted branch range such as {@code "main..feature"}, or {@code null} if unavailable
   */
  static @Nullable String extractComparePanelRange(@NotNull CompareBranchesDiffPanel panel) {
    return extractComparePanelRange(
        panel,
        CompareBranchesFields.BRANCH_NAME,
        CompareBranchesFields.CURRENT_BRANCH_NAME,
        CompareBranchesFields.VCS_SETTINGS
    );
  }

  /**
   * Reads branch comparison range from a {@link CompareBranchesDiffPanel}-shaped instance whose
   * branch fields have no public getters in the platform API.
   *
   * @param panel candidate panel object
   * @return formatted branch range such as {@code "main..feature"}, or {@code null} if unavailable
   */
  public static @Nullable String extractComparePanelRangeFromFields(@NotNull Object panel) {
    Class<?> cls = panel.getClass();
    return extractComparePanelRange(
        panel,
        resolveTypedFieldInHierarchy(cls, "myBranchName", String.class),
        resolveTypedFieldInHierarchy(cls, "myCurrentBranchName", String.class),
        resolveTypedFieldInHierarchy(cls, "myVcsSettings", DvcsCompareSettings.class)
    );
  }

  /**
   * Reports whether the internal VCS UI fields resolved with their expected types.
   *
   * @return reflection diagnostics snapshot
   */
  static @NotNull VcsPlatformBridge.ReflectionDiagnostics checkDiagnostics() {
    boolean popupAvailable = ChangesBrowserFields.POPUP_MENU_GROUP != null;
    boolean compareAvailable = CompareBranchesFields.BRANCH_NAME != null
        && CompareBranchesFields.CURRENT_BRANCH_NAME != null
        && CompareBranchesFields.VCS_SETTINGS != null;
    return new VcsPlatformBridge.ReflectionDiagnostics(popupAvailable, compareAvailable);
  }

  private static @Nullable String extractComparePanelRange(
      @NotNull Object panel,
      @Nullable Field branchNameField,
      @Nullable Field currentBranchNameField,
      @Nullable Field vcsSettingsField
  ) {
    String otherBranch = readField(branchNameField, panel) instanceof String s
        ? VcsPlatformBridgeImpl.trimToNull(s)
        : null;
    String currentBranch = readField(currentBranchNameField, panel) instanceof String s
        ? VcsPlatformBridgeImpl.trimToNull(s)
        : null;
    if (otherBranch == null || currentBranch == null) {
      return null;
    }
    Object settings = readField(vcsSettingsField, panel);
    boolean swapped = settings instanceof DvcsCompareSettings compareSettings
        && compareSettings.shouldSwapSidesInCompareBranches();
    return swapped ? currentBranch + ".." + otherBranch : otherBranch + ".." + currentBranch;
  }

  private static @Nullable Field resolveTypedFieldInHierarchy(
      @NotNull Class<?> ownerClass,
      @NotNull String fieldName,
      @NotNull Class<?> expectedType
  ) {
    Field field = resolveFieldInHierarchy(ownerClass, fieldName);
    if (field != null && !expectedType.isAssignableFrom(field.getType())) {
      LOG.debug(
          "Field " + ownerClass.getName() + "." + fieldName + " has unexpected type " + field.getType().getName()
      );
      return null;
    }
    return field;
  }

  private static @Nullable Field resolveFieldInHierarchy(@NotNull Class<?> ownerClass, @NotNull String fieldName) {
    for (Class<?> cur = ownerClass; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
      Field field = resolveDeclaredField(cur, fieldName);
      if (field != null) {
        return field;
      }
    }
    return null;
  }

  private static @Nullable Field resolveDeclaredField(@NotNull Class<?> ownerClass, @NotNull String fieldName) {
    try {
      Field field = ownerClass.getDeclaredField(fieldName);
      if (!field.trySetAccessible()) {
        LOG.debug("Field " + ownerClass.getName() + "." + fieldName + " is not accessible");
        return null;
      }
      return field;
    } catch (NoSuchFieldException | SecurityException e) {
      LOG.debug("Could not resolve field " + ownerClass.getName() + "." + fieldName, e);
      return null;
    }
  }

  private static @Nullable Object readField(@Nullable Field field, @NotNull Object target) {
    if (field == null) {
      return null;
    }
    try {
      return field.get(target);
    } catch (IllegalAccessException | IllegalArgumentException ignored) {
      return null;
    }
  }
}
