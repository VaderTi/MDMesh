package com.mdmesh.notificationrules;

import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/** Shared input and dropdown construction for rule editor forms. */
final class EditorFields {
    private EditorFields() { }

    static EditText input(Context context, LinearLayout parent, String hint, String value,
                          int maxLength, boolean singleLine, int limitError,
                          boolean showCharacterCount) {
        TextInputLayout field = new TextInputLayout(context);
        field.setHint(hint);
        if (showCharacterCount) field.setHelperText(context.getString(R.string.character_count, 0, maxLength));
        TextInputEditText editText = new TextInputEditText(field.getContext());
        editText.setTag(field);
        editText.setSingleLine(singleLine);
        if (!singleLine) {
            editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            editText.setMinLines(2);
            editText.setMaxLines(3);
            editText.setGravity(Gravity.TOP | Gravity.START);
        }
        editText.setFilters(new InputFilter[]{codePointLimit(context, maxLength, field, limitError)});
        editText.setText(value);
        if (showCharacterCount) field.setHelperText(context.getString(R.string.character_count,
                value.codePointCount(0, value.length()), maxLength));
        editText.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (showCharacterCount) field.setHelperText(context.getString(R.string.character_count,
                        Character.codePointCount(s, 0, s.length()), maxLength));
                if (field.getError() != null) field.setError(null);
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        field.addView(editText, new TextInputLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(context, 6), 0, dp(context, 4));
        parent.addView(field, params);
        return editText;
    }

    static EditText numericInput(Context context, LinearLayout parent, String hint,
                                 String value, int maxLength) {
        EditText field = input(context, parent, hint, value, maxLength, true,
                R.string.input_limit_reached, false);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
        return field;
    }

    static void setInputError(EditText field, CharSequence error) {
        Object tag = field.getTag();
        if (tag instanceof TextInputLayout) ((TextInputLayout) tag).setError(error);
    }

    static void setValidationChangedListener(EditText field, Runnable listener) {
        Object tag = field.getTag();
        if (tag instanceof TextInputLayout) ((TextInputLayout) tag).setTag(listener);
    }

    static MaterialAutoCompleteTextView dropdown(Context context, LinearLayout parent,
                                                  String hint, String[] options) {
        TextInputLayout container = new TextInputLayout(context, null,
                com.google.android.material.R.attr.textInputOutlinedExposedDropdownMenuStyle);
        container.setHint(hint);
        container.setEndIconMode(TextInputLayout.END_ICON_DROPDOWN_MENU);
        MaterialAutoCompleteTextView menu = (MaterialAutoCompleteTextView) LayoutInflater
                .from(container.getContext()).inflate(R.layout.rule_dropdown, container, false);
        menu.setInputType(InputType.TYPE_NULL);
        menu.setSingleLine(false);
        menu.setEllipsize(null);
        menu.setSimpleItems(options);
        if (options.length > 0) menu.setText(options[0], false);
        container.addView(menu, new TextInputLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(context, 6), 0, dp(context, 4));
        parent.addView(container, params);
        return menu;
    }

    static int selectedIndex(MaterialAutoCompleteTextView menu, String[] options) {
        String selected = menu.getText().toString();
        for (int i = 0; i < options.length; i++) if (options[i].equals(selected)) return i;
        return 0;
    }

    static void select(MaterialAutoCompleteTextView menu, String[] options, int index) {
        if (options.length == 0) return;
        menu.setText(options[Math.max(0, Math.min(options.length - 1, index))], false);
    }

    private static InputFilter codePointLimit(Context context, int maxLength,
                                               TextInputLayout field, int errorResource) {
        return (source, start, end, dest, dstart, dend) -> {
            int prefix = Character.codePointCount(dest, 0, dstart);
            int suffix = Character.codePointCount(dest, dend, dest.length());
            int allowed = maxLength - prefix - suffix;
            int inserted = Character.codePointCount(source, start, end);
            if (inserted <= allowed) return null;
            field.setError(context.getString(errorResource, maxLength));
            Object listener = field.getTag();
            if (listener instanceof Runnable) ((Runnable) listener).run();
            return dest.subSequence(dstart, dend);
        };
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
