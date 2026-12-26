/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.lsp.models;

import java.util.Comparator;

/**
 * @author Akash Yadav
 */
class CompletionItemComparator {
  static boolean isLongBoilerplateSnippet(CompletionItem item) {
    if (item == null) {
      return false;
    }
    if (item.getCompletionKind() != CompletionItemKind.SNIPPET) {
      return false;
    }
    String insert = item.getInsertText();
    if (insert.indexOf('\n') >= 0 || insert.length() > 48) {
      return true;
    }
    String label = item.getIdeLabel();
    return label.length() > 14;
  }

  static int compare(CompletionItem one, CompletionItem two) {
    int matchCmp = Integer.compare(one.getMatchLevel().ordinal(), two.getMatchLevel().ordinal());
    if (matchCmp != 0) {
      return matchCmp;
    }

    int aiCmp = Boolean.compare(two.isAiPrediction(), one.isAiPrediction());
    if (aiCmp != 0) {
      return aiCmp;
    }

    // Keep long multi-line/boilerplate snippets ranked below exact and short symbol/keyword matches
    boolean longSnipOne = isLongBoilerplateSnippet(one);
    boolean longSnipTwo = isLongBoilerplateSnippet(two);
    int snipCmp = Boolean.compare(longSnipOne, longSnipTwo);
    if (snipCmp != 0) {
      return snipCmp;
    }

    long recencyTwo = CompletionRecencyTracker.getRecencyRank(two.getIdeLabel());
    long recencyOne = CompletionRecencyTracker.getRecencyRank(one.getIdeLabel());
    int recencyCmp = Long.compare(recencyTwo, recencyOne);
    if (recencyCmp != 0) {
      return recencyCmp;
    }

    int lenCmp = Integer.compare(one.getIdeLabel().length(), two.getIdeLabel().length());
    if (lenCmp != 0) {
      return lenCmp;
    }

    boolean kwOne = one.getCompletionKind() == CompletionItemKind.KEYWORD;
    boolean kwTwo = two.getCompletionKind() == CompletionItemKind.KEYWORD;
    int kwCmp = Boolean.compare(kwTwo, kwOne);
    if (kwCmp != 0) {
      return kwCmp;
    }

    return Comparator.comparing(
            (CompletionItem item) -> item.getIdeSortText(),
            Comparator.nullsLast(String::compareTo))
        .thenComparing(item -> item.getIdeLabel(), Comparator.nullsLast(String::compareTo))
        .compare(one, two);
  }
}
