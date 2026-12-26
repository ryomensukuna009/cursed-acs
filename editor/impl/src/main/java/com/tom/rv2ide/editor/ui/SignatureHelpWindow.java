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

package com.tom.rv2ide.editor.ui;

import static com.tom.rv2ide.editor.R.attr;

import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.tom.rv2ide.lsp.models.SignatureHelp;
import com.tom.rv2ide.lsp.models.SignatureInformation;
import com.tom.rv2ide.utils.ResourceUtilsKt;
import io.github.rosemoe.sora.event.SelectionChangeEvent;
import io.github.rosemoe.sora.widget.base.EditorPopupWindow;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An {@link EditorPopupWindow} used to show signature help.
 *
 * @author Akash Yadav
 */
public class SignatureHelpWindow extends BaseEditorWindow {

  private static final Logger LOG = LoggerFactory.getLogger(SignatureHelpWindow.class);

  /**
   * Create a signature help popup window for editor
   *
   * @param editor The editor.
   */
  public SignatureHelpWindow(@NonNull IDEEditor editor) {
    super(editor);

    editor.subscribeEvent(
        SelectionChangeEvent.class,
        (event, unsubscribe) -> {
          if (isShowing()) {
            dismiss();
          }
        });
  }

  public void setupAndDisplay(SignatureHelp signature) {
    if (signature == null
        || signature.getSignatures() == null
        || signature.getSignatures().isEmpty()) {
      if (isShowing()) {
        dismiss();
      }

      return;
    }

    final var signatureText = createSignatureText(signature);

    if (signatureText == null || signatureText.length() == 0) {
      if (isShowing()) {
        dismiss();
      }
      return;
    }

    this.text.setText(signatureText);
    displayWindow();
  }

  @Nullable
  private CharSequence createSignatureText(@NonNull SignatureHelp signature) {
    final List<SignatureInformation> incoming = signature.getSignatures();
    if (incoming == null || incoming.isEmpty()) {
      return null;
    }

    final int activeSignature = signature.getActiveSignature();
    final int activeParameter = signature.getActiveParameter();
    final SpannableStringBuilder sb = new SpannableStringBuilder();

    if (activeSignature < 0 || activeParameter < 0) {
      LOG.debug("activeSignature: {}, activeParameter: {}", activeSignature, activeParameter);
      return null;
    }

    final List<SignatureInformation> signatures = new ArrayList<>(incoming.size());
    for (final var info : incoming) {
      if (info != null) {
        signatures.add(info);
      }
    }

    var count = signatures.size();
    if (count == 0 || activeSignature >= count) {
      LOG.debug("Active signature is invalid. Active: {}, Size: {}", activeSignature, count);
      return null;
    }

    // Filter applicable signatures into a fresh list without mutating incoming lists
    final List<SignatureInformation> applicable = new ArrayList<>(count);
    for (final var info : signatures) {
      final var rawParams = info.getParameters();
      final int paramCount = rawParams == null ? 0 : rawParams.size();
      final boolean matches =
          (paramCount == 0 && activeParameter == 0) || activeParameter < paramCount;
      if (matches) {
        applicable.add(info);
      } else {
        LOG.debug("Skipping {} params={} active={}", info, paramCount, activeParameter);
      }
    }

    count = applicable.size();
    if (count == 0) {
      return null;
    }

    for (var i = 0; i < count; i++) {
      final var info = applicable.get(i);
      formatSignature(info, activeParameter, sb);
      if (i != count - 1) {
        sb.append('\n');
      }
    }

    return sb;
  }

  /**
   * Formats (highlights) a method signature
   *
   * @param signature  Signature information
   * @param paramIndex Currently active parameter index
   * @param result     The builder to append spanned text to.
   */
  private void formatSignature(
      @NonNull SignatureInformation signature,
      int paramIndex,
      SpannableStringBuilder result) {

    String rawLabel = signature.getLabel();
    if (rawLabel == null || rawLabel.isEmpty()) {
      return;
    }
    int parenIdx = rawLabel.indexOf('(');
    String name = parenIdx >= 0 ? rawLabel.substring(0, parenIdx) : rawLabel;

    final var foreground = ResourceUtilsKt.resolveAttr(getEditor().getContext(),
        attr.colorOnSecondaryContainer);
    final var paramSelected = 0xffff6060;
    final var operators = 0xff4fc3f7;

    result.append(
        name, new ForegroundColorSpan(foreground), SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
    result.append(
        "(", new ForegroundColorSpan(operators), SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);

    final var rawParams = signature.getParameters();
    final var params =
        rawParams == null ? new ArrayList<com.tom.rv2ide.lsp.models.ParameterInformation>() : new ArrayList<>(rawParams);
    for (int i = 0; i < params.size(); i++) {
      final var info = params.get(i);
      if (info == null) {
        continue;
      }
      final var paramLabel = info.getLabel() == null ? "" : info.getLabel();
      int color = (paramIndex >= 0 && paramIndex < params.size() && i == paramIndex)
          ? paramSelected
          : foreground;
      if (i == params.size() - 1) {
        result.append(
            paramLabel,
            new ForegroundColorSpan(color),
            SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
      } else {
        result.append(
            paramLabel,
            new ForegroundColorSpan(color),
            SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
        result.append(
            ",",
            new ForegroundColorSpan(operators),
            SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
        result.append(" ");
      }
    }
    result.append(
        ")", new ForegroundColorSpan(0xff4fc3f7), SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
  }
}
