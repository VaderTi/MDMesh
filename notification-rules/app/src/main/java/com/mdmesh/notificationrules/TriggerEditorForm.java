package com.mdmesh.notificationrules;

import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import com.google.android.material.textfield.MaterialAutoCompleteTextView;

/** Builds trigger editor fields while leaving draft state and persistence to MainActivity. */
final class TriggerEditorForm {
    interface Fields {
        void addSample(String title, String detail);
        MaterialAutoCompleteTextView addDropdown(String hint, String[] options);
        EditText addInput(String hint, String value, int maxLength, int errorResource);
        TextView addText(String value);
    }

    static final class Model {
        String sampleTitle;
        String sampleText;
        String sourceHint;
        String[] sourceLabels;
        int selectedSourceIndex;
        String sourceHelp;
        String matchHint;
        String[] matchLabels;
        int selectedMatchIndex;
        String keywordHint;
        String keyword;
        int keywordLimit;
        int keywordLimitError;
        boolean duplicateError;
        String duplicateMessage;
        String searchHelp;
        String modePrompt;
        String[] modeLabels;
        int selectedModeIndex;
        String modeHelp;
        String cooldownHint;
        String[] cooldownLabels;
        int selectedCooldownIndex;
        String cooldownHelp;
    }

    static final class Controls {
        final MaterialAutoCompleteTextView sourceApp;
        final MaterialAutoCompleteTextView matchType;
        final EditText keyword;
        final TextView duplicateError;
        final MaterialAutoCompleteTextView mode;
        final MaterialAutoCompleteTextView cooldown;

        Controls(MaterialAutoCompleteTextView sourceApp, MaterialAutoCompleteTextView matchType,
                 EditText keyword, TextView duplicateError, MaterialAutoCompleteTextView mode,
                 MaterialAutoCompleteTextView cooldown) {
            this.sourceApp = sourceApp;
            this.matchType = matchType;
            this.keyword = keyword;
            this.duplicateError = duplicateError;
            this.mode = mode;
            this.cooldown = cooldown;
        }
    }

    private TriggerEditorForm() { }

    static Controls render(Model model, Fields fields, Runnable onDuplicateEdited) {
        if (model.sampleText != null) fields.addSample(model.sampleTitle, model.sampleText);
        MaterialAutoCompleteTextView sourceApp = fields.addDropdown(model.sourceHint, model.sourceLabels);
        select(sourceApp, model.sourceLabels, model.selectedSourceIndex);
        fields.addText(model.sourceHelp);
        MaterialAutoCompleteTextView matchType = fields.addDropdown(model.matchHint, model.matchLabels);
        select(matchType, model.matchLabels, model.selectedMatchIndex);
        EditText keyword = fields.addInput(model.keywordHint, model.keyword,
                model.keywordLimit, model.keywordLimitError);
        TextView duplicateError = fields.addText(model.duplicateError ? model.duplicateMessage : "");
        duplicateError.setVisibility(model.duplicateError ? View.VISIBLE : View.GONE);
        keyword.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (duplicateError.getVisibility() == View.VISIBLE) {
                    duplicateError.setVisibility(View.GONE);
                    onDuplicateEdited.run();
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        fields.addText(model.searchHelp);
        fields.addText(model.modePrompt);
        MaterialAutoCompleteTextView mode = fields.addDropdown(model.modePrompt, model.modeLabels);
        select(mode, model.modeLabels, model.selectedModeIndex);
        fields.addText(model.modeHelp);
        MaterialAutoCompleteTextView cooldown = fields.addDropdown(model.cooldownHint, model.cooldownLabels);
        select(cooldown, model.cooldownLabels, model.selectedCooldownIndex);
        fields.addText(model.cooldownHelp);
        return new Controls(sourceApp, matchType, keyword, duplicateError, mode, cooldown);
    }

    private static void select(MaterialAutoCompleteTextView menu, String[] options, int index) {
        if (options.length == 0) return;
        menu.setText(options[Math.max(0, Math.min(options.length - 1, index))], false);
    }
}
