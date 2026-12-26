/************************************************************************************
 * This file is part of AndroidIDE.
 *
 *
 *
 * AndroidIDE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidIDE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 *
 **************************************************************************************/

package com.tom.rv2ide.tasks.callables;

import android.content.Context;
import androidx.annotation.Nullable;
import com.tom.rv2ide.adapters.viewholders.FileTreeViewHolder;
import com.tom.rv2ide.adapters.viewholders.FileTreeViewHolder.TreeRowStateProvider;
import com.unnamed.b.atv.model.TreeNode;
import java.io.File;
import java.io.FileFilter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Callable;

public class FileTreeCallable implements Callable<Boolean> {

  public enum SortMode {
    NAME,
    TYPE,
    MODIFIED
  }

  private final Context ctx;
  private final TreeNode parent;
  private final File file;
  private final boolean showHidden;
  private final SortMode sortMode;
  @Nullable private final TreeRowStateProvider stateProvider;

  public FileTreeCallable(Context ctx, TreeNode parent, File file) {
    this(ctx, parent, file, true, SortMode.NAME, null);
  }

  public FileTreeCallable(
      Context ctx,
      TreeNode parent,
      File file,
      boolean showHidden,
      SortMode sortMode,
      @Nullable TreeRowStateProvider stateProvider) {
    this.ctx = ctx;
    this.parent = parent;
    this.file = file;
    this.showHidden = showHidden;
    this.sortMode = sortMode != null ? sortMode : SortMode.NAME;
    this.stateProvider = stateProvider;
  }

  @Override
  public Boolean call() throws Exception {
    File[] files = showHidden ? file.listFiles() : file.listFiles(new HiddenFilesFilter());
    if (files == null) {
      files = new File[0];
    }
    getNodeFromArray(files, parent);
    return true;
  }

  private void getNodeFromArray(File[] files, TreeNode parent) {
    sortFiles(files, sortMode);
    for (File f : files) {
      TreeNode node = new TreeNode(f);
      node.setViewHolder(new FileTreeViewHolder(ctx, stateProvider));
      parent.addChild(node, false);
    }
  }

  public static void sortFiles(File[] files, SortMode mode) {
    if (files == null || files.length == 0) {
      return;
    }
    final Comparator<File> secondary;
    switch (mode) {
      case TYPE:
        secondary = new SortFileType();
        break;
      case MODIFIED:
        secondary = new SortFileModified();
        break;
      case NAME:
      default:
        secondary = new SortFileName();
        break;
    }
    Arrays.sort(
        files,
        (f1, f2) -> {
          if (f1.isDirectory() != f2.isDirectory()) {
            return f1.isDirectory() ? -1 : 1;
          }
          return secondary.compare(f1, f2);
        });
  }

  public static class HiddenFilesFilter implements FileFilter {

    @Override
    public boolean accept(File p1) {
      return !p1.getName().startsWith(".");
    }
  }

  public static class SortFileName implements Comparator<File> {
    @Override
    public int compare(File f1, File f2) {
      return f1.getName().compareToIgnoreCase(f2.getName());
    }
  }

  public static class SortFileType implements Comparator<File> {
    @Override
    public int compare(File f1, File f2) {
      if (f1.isDirectory() && f2.isDirectory()) {
        return f1.getName().compareToIgnoreCase(f2.getName());
      }
      String ext1 = extensionOf(f1.getName());
      String ext2 = extensionOf(f2.getName());
      int extCmp = ext1.compareToIgnoreCase(ext2);
      return extCmp != 0 ? extCmp : f1.getName().compareToIgnoreCase(f2.getName());
    }

    private String extensionOf(String name) {
      int idx = name.lastIndexOf('.');
      return idx > 0 ? name.substring(idx + 1) : "";
    }
  }

  public static class SortFileModified implements Comparator<File> {
    @Override
    public int compare(File f1, File f2) {
      int cmp = Long.compare(f2.lastModified(), f1.lastModified());
      return cmp != 0 ? cmp : f1.getName().compareToIgnoreCase(f2.getName());
    }
  }

  public static class SortFolder implements Comparator<File> {
    @Override
    public int compare(File f1, File f2) {
      if (f1.isDirectory() == f2.isDirectory()) return 0;
      else if (f1.isDirectory() && !f2.isDirectory()) return -1;
      else return 1;
    }
  }
}
