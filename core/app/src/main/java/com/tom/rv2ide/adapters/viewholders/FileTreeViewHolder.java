package com.tom.rv2ide.adapters.viewholders;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import androidx.annotation.Nullable;
import com.blankj.utilcode.util.SizeUtils;
import com.tom.rv2ide.databinding.LayoutFiletreeItemBinding;
import com.tom.rv2ide.ui.FileTreeRowLayout;
import com.tom.rv2ide.ui.design.DesignTokens;
import com.tom.rv2ide.utils.FileIconManager;
import com.tom.rv2ide.utils.FileTreeGitStatusHelper.GitFileBadge;
import com.unnamed.b.atv.model.TreeNode;
import java.io.File;

/**
 * Dual-theme File Manager row holder with indent guides, Lucide/language icons, Git status badges,
 * swipe actions, and long-press multi-select indicator.
 */
public class FileTreeViewHolder extends TreeNode.BaseNodeViewHolder<File> {

  public interface TreeRowStateProvider {
    boolean isActiveOpenFile(File file);

    default boolean isOpenTabFile(File file) {
      return false;
    }

    boolean isSelected(File file);

    default boolean isMultiSelectMode() {
      return false;
    }

    default boolean isMultiSelected(File file) {
      return false;
    }

    @Nullable
    GitFileBadge getGitBadge(File file);

    @Nullable
    Integer getDirectoryChildCount(File dir);

    void onRowMoreClicked(TreeNode node, File file);

    default void onChevronClicked(TreeNode node, File file) {}

    default void onRowSwipeRename(TreeNode node, File file) {}

    default void onRowSwipeDelete(TreeNode node, File file) {}
  }

  private LayoutFiletreeItemBinding binding;
  @Nullable private final TreeRowStateProvider stateProvider;
  @Nullable private TreeNode boundNode;
  @Nullable private File boundFile;

  public FileTreeViewHolder(Context context) {
    this(context, null);
  }

  public FileTreeViewHolder(Context context, @Nullable TreeRowStateProvider stateProvider) {
    super(context);
    this.stateProvider = stateProvider;
  }

  @Override
  public View createNodeView(TreeNode node, File file) {
    this.binding = LayoutFiletreeItemBinding.inflate(LayoutInflater.from(context));
    this.boundNode = node;
    this.boundFile = file;

    final int dp15 = SizeUtils.dp2px(15f);
    final int dp8 = SizeUtils.dp2px(8f);
    final int indentDepth = Math.max(0, node.getLevel() - 1);

    final FileTreeRowLayout root = binding.filetreeRowRoot;
    root.setIndentLevel(indentDepth);
    root.setPaddingRelative(
        dp8 + (dp15 * indentDepth),
        root.getPaddingTop(),
        root.getPaddingRight(),
        root.getPaddingBottom());

    root.setOnSwipeRename(
        () -> {
          if (stateProvider != null && boundNode != null && boundFile != null) {
            stateProvider.onRowSwipeRename(boundNode, boundFile);
          }
          return kotlin.Unit.INSTANCE;
        });
    root.setOnSwipeDelete(
        () -> {
          if (stateProvider != null && boundNode != null && boundFile != null) {
            stateProvider.onRowSwipeDelete(boundNode, boundFile);
          }
          return kotlin.Unit.INSTANCE;
        });

    binding.filetreeName.setText(file.getName().isEmpty() ? file.getAbsolutePath() : file.getName());

    if (file.isDirectory()) {
      binding.filetreeChevron.setVisibility(View.VISIBLE);
      binding.filetreeChevron.setRotation(node.isExpanded() ? 90f : 0f);
      binding.filetreeChevron.setOnClickListener(
          v -> {
            if (stateProvider != null && boundNode != null && boundFile != null) {
              stateProvider.onChevronClicked(boundNode, boundFile);
            }
          });
      binding.filetreeChevron.setClickable(true);
    } else {
      binding.filetreeChevron.setVisibility(View.INVISIBLE);
      binding.filetreeChevron.setRotation(0f);
      binding.filetreeChevron.setOnClickListener(null);
      binding.filetreeChevron.setClickable(false);
    }

    binding.filetreeRowMore.setOnClickListener(
        v -> {
          if (stateProvider != null && boundNode != null && boundFile != null) {
            stateProvider.onRowMoreClicked(boundNode, boundFile);
          }
        });

    refreshVisualState();
    return root;
  }

  public void refreshVisualState() {
    if (binding == null || boundFile == null || boundNode == null) {
      return;
    }

    final boolean expanded = boundNode.isExpanded();
    final boolean isDimmed = FileIconManager.isDimmedPath(boundFile);
    final boolean isActive =
        stateProvider != null && stateProvider.isActiveOpenFile(boundFile);
    final boolean isOpenTab =
        stateProvider != null && stateProvider.isOpenTabFile(boundFile);
    final boolean isSelected =
        stateProvider != null && stateProvider.isSelected(boundFile);
    final boolean multiMode =
        stateProvider != null && stateProvider.isMultiSelectMode();
    final boolean multiSelected =
        stateProvider != null && stateProvider.isMultiSelected(boundFile);
    final GitFileBadge badge =
        stateProvider != null ? stateProvider.getGitBadge(boundFile) : null;

    final FileIconManager.FileIconSpec spec =
        FileIconManager.getIconSpec(boundFile, expanded);
    binding.filetreeIcon.setImageResource(spec.getIconRes());
    final int tintColor =
        (boundFile != null && !boundFile.isDirectory())
            ? com.tom.rv2ide.utils.FileTypeColorPalette.colorForPath(
                binding.filetreeIcon.getContext(), boundFile.getName())
            : spec.getTintColor();
    binding.filetreeIcon.setImageTintList(ColorStateList.valueOf(tintColor));

    final FileTreeRowLayout rowRoot = binding.filetreeRowRoot;
    rowRoot.setActiveOpenFile(isActive);
    rowRoot.setTreeSelected(!isActive && isSelected);
    rowRoot.setMultiSelected(multiSelected);
    rowRoot.setAlpha(isDimmed ? 0.54f : 1.0f);

    if (binding.filetreeOpenDot != null) {
      if (isOpenTab) {
        android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
        dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dot.setColor(DesignTokens.accent(context));
        binding.filetreeOpenDot.setBackground(dot);
        binding.filetreeOpenDot.setAlpha(isActive ? 1.0f : 0.72f);
        binding.filetreeOpenDot.setVisibility(View.VISIBLE);
      } else {
        binding.filetreeOpenDot.setVisibility(View.GONE);
      }
    }

    if (multiMode) {
      binding.filetreeMultiselectCheck.setVisibility(View.VISIBLE);
      binding.filetreeMultiselectCheck.setAlpha(multiSelected ? 1.0f : 0.28f);
      binding.filetreeMultiselectCheck.setImageTintList(
          ColorStateList.valueOf(
              multiSelected
                  ? DesignTokens.accent(context)
                  : DesignTokens.textSecondary(context)));
    } else {
      binding.filetreeMultiselectCheck.setVisibility(View.GONE);
    }

    if (isActive || multiSelected) {
      binding.filetreeName.setTextColor(DesignTokens.textPrimary(context));
      binding.filetreeName.setTypeface(DesignTokens.figtreeSemibold(context));
    } else if (badge != null && !isDimmed) {
      binding.filetreeName.setTextColor(badge.getColor());
      binding.filetreeName.setTypeface(DesignTokens.figtreeMedium(context));
    } else if (isDimmed) {
      binding.filetreeName.setTextColor(DesignTokens.textSecondary(context));
      binding.filetreeName.setTypeface(DesignTokens.figtreeRegular(context));
    } else {
      binding.filetreeName.setTextColor(DesignTokens.textPrimary(context));
      binding.filetreeName.setTypeface(DesignTokens.figtreeRegular(context));
    }

    if (boundFile.isDirectory() && !isDimmed && stateProvider != null) {
      final Integer count = stateProvider.getDirectoryChildCount(boundFile);
      if (count != null && count > 0) {
        binding.filetreeHint.setText(String.valueOf(count));
        binding.filetreeHint.setTextColor(DesignTokens.textSecondary(context));
        binding.filetreeHint.setVisibility(View.VISIBLE);
      } else {
        binding.filetreeHint.setVisibility(View.GONE);
      }
    } else {
      binding.filetreeHint.setVisibility(View.GONE);
    }

    if (badge != null && !isDimmed) {
      binding.filetreeGitBadge.setText(badge.getCode());
      binding.filetreeGitBadge.setTextColor(badge.getColor());
      binding.filetreeGitBadge.setVisibility(View.VISIBLE);
    } else {
      binding.filetreeGitBadge.setVisibility(View.GONE);
    }
  }

  private void updateChevronAndFolderIcon(boolean expanded, boolean animate) {
    if (binding == null) {
      return;
    }
    final float targetRotation = expanded ? 90f : 0f;
    if (animate) {
      binding.filetreeChevron.animate().rotation(targetRotation).setDuration(140L).start();
    } else {
      binding.filetreeChevron.setRotation(targetRotation);
    }
    if (boundFile != null && boundFile.isDirectory()) {
      final FileIconManager.FileIconSpec spec =
          FileIconManager.getIconSpec(boundFile, expanded);
      binding.filetreeIcon.setImageResource(spec.getIconRes());
      final int tintColor =
          (boundFile != null && !boundFile.isDirectory())
              ? com.tom.rv2ide.utils.FileTypeColorPalette.colorForPath(
                  binding.filetreeIcon.getContext(), boundFile.getName())
              : spec.getTintColor();
      binding.filetreeIcon.setImageTintList(ColorStateList.valueOf(tintColor));
    }
  }

  protected LinearLayout applyPadding(
      final TreeNode node, final LayoutFiletreeItemBinding binding, final int padding) {
    final var root = binding.getRoot();
    root.setPaddingRelative(
        root.getPaddingLeft() + (padding * (node.getLevel() - 1)),
        root.getPaddingTop(),
        root.getPaddingRight(),
        root.getPaddingBottom());
    return root;
  }

  protected int getIconForFile(final File file) {
    return FileIconManager.INSTANCE.getIconForFile(file.getName(), file.isDirectory());
  }

  public void updateChevron(boolean expanded) {
    setLoading(false);
    updateChevronAndFolderIcon(expanded, true);
  }

  public void updateChevronImmediate(boolean expanded) {
    setLoading(false);
    updateChevronAndFolderIcon(expanded, false);
  }

  public void setLoading(boolean loading) {
    if (binding == null) {
      return;
    }
    binding.chevronLoadingSwitcher.setDisplayedChild(loading ? 1 : 0);
  }
}
