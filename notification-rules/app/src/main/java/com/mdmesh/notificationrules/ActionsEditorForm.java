package com.mdmesh.notificationrules;

import android.widget.EditText;
import android.widget.TextView;

import com.google.android.material.materialswitch.MaterialSwitch;

/** Builds action editor fields; platform actions and draft ownership stay in MainActivity. */
final class ActionsEditorForm {
    interface Fields {
        void addHeading(String value);
        MaterialSwitch addSwitch(String title, boolean checked);
        EditText addInput(String hint, String value, int maxLength, int errorResource);
        EditText addNumericInput(String hint, String value, int maxLength);
        TextView addText(String value);
        void addButton(String title, Runnable action);
    }

    static final class Model {
        String settingsHeading;
        String soundSwitchLabel;
        String selectedSoundText;
        String soundAccessibility;
        boolean soundEnabled;
        String vibrationLabel;
        boolean vibrationEnabled;
        String notificationLabel;
        boolean notificationEnabled;
        String messageHint;
        String message;
        int messageLimit;
        int messageLimitError;
        String chooseSoundLabel;
        String durationHint;
        String duration;
        int durationInputLimit;
        String durationHelp;
    }

    static final class Controls {
        final MaterialSwitch sound;
        final MaterialSwitch vibration;
        final MaterialSwitch notification;
        final EditText message;
        final TextView soundLabel;
        final EditText duration;

        Controls(MaterialSwitch sound, MaterialSwitch vibration, MaterialSwitch notification,
                 EditText message, TextView soundLabel, EditText duration) {
            this.sound = sound;
            this.vibration = vibration;
            this.notification = notification;
            this.message = message;
            this.soundLabel = soundLabel;
            this.duration = duration;
        }
    }

    private ActionsEditorForm() { }

    static Controls render(Model model, Fields fields, Runnable chooseSound) {
        fields.addHeading(model.settingsHeading);
        MaterialSwitch sound = fields.addSwitch(model.soundSwitchLabel, model.soundEnabled);
        MaterialSwitch vibration = fields.addSwitch(model.vibrationLabel, model.vibrationEnabled);
        MaterialSwitch notification = fields.addSwitch(model.notificationLabel, model.notificationEnabled);
        EditText message = fields.addInput(model.messageHint, model.message,
                model.messageLimit, model.messageLimitError);
        TextView soundLabel = fields.addText(model.selectedSoundText);
        soundLabel.setContentDescription(model.soundAccessibility);
        fields.addButton(model.chooseSoundLabel, chooseSound);
        EditText duration = fields.addNumericInput(model.durationHint, model.duration, model.durationInputLimit);
        fields.addText(model.durationHelp);
        return new Controls(sound, vibration, notification, message, soundLabel, duration);
    }
}
