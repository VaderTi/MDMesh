package com.mdmesh.notificationrules;

import android.widget.EditText;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;

/** Builds the main rule editor form; validation and persistence remain with MainActivity. */
final class RuleEditorForm {
    interface Fields {
        MaterialSwitch addSwitch(String title, boolean checked);
        EditText addNameField(String hint, String value, int maxLength, int errorResource);
        void addCard(String title, String detail, Runnable action);
        MaterialButton addButton(String title, Runnable action, int icon);
    }

    interface Actions {
        void onEnabledChanged(boolean enabled);
        void onOpenTrigger(EditText nameField);
        void onOpenActions(EditText nameField);
        void onSave(EditText nameField);
        void onCancel();
        void onDelete();
    }

    static final class Model {
        String enabledLabel;
        boolean enabled;
        String nameHint;
        String name;
        int nameLimit;
        int nameLimitError;
        String triggerTitle;
        String triggerSummary;
        String actionsTitle;
        String actionsSummary;
        String saveLabel;
        String cancelLabel;
        String deleteLabel;
        boolean showDelete;
    }

    static final class Controls {
        final MaterialSwitch enabled;
        final EditText name;
        final MaterialButton save;

        Controls(MaterialSwitch enabled, EditText name, MaterialButton save) {
            this.enabled = enabled;
            this.name = name;
            this.save = save;
        }
    }

    private RuleEditorForm() { }

    static Controls render(Model model, Fields fields, Actions actions) {
        MaterialSwitch enabled = fields.addSwitch(model.enabledLabel, model.enabled);
        enabled.setOnCheckedChangeListener((view, checked) -> actions.onEnabledChanged(checked));
        EditText name = fields.addNameField(model.nameHint, model.name, model.nameLimit, model.nameLimitError);
        fields.addCard(model.triggerTitle, model.triggerSummary, () -> actions.onOpenTrigger(name));
        fields.addCard(model.actionsTitle, model.actionsSummary, () -> actions.onOpenActions(name));
        MaterialButton save = fields.addButton(model.saveLabel, () -> actions.onSave(name), android.R.drawable.ic_menu_save);
        fields.addButton(model.cancelLabel, actions::onCancel, 0);
        if (model.showDelete) fields.addButton(model.deleteLabel, actions::onDelete, 0);
        return new Controls(enabled, name, save);
    }
}
