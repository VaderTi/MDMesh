package com.mdmesh.notificationrules;

import android.content.Context;
import android.content.res.Configuration;
import android.test.InstrumentationTestCase;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import java.util.Collections;
import java.util.Locale;

public final class EditorTypographyTest extends InstrumentationTestCase {
    public void testLargeTextWrapsSelectedSourceAndMenuItem() throws Throwable {
        runTestOnUiThread(() -> {
            Configuration config = new Configuration();
            config.setLocale(Locale.forLanguageTag("ru"));
            config.fontScale = 1.65f;
            Context context = new ContextThemeWrapper(
                    getInstrumentation().getTargetContext().createConfigurationContext(config),
                    R.style.Theme_NotifyRules);
            LinearLayout parent = new LinearLayout(context);
            parent.setOrientation(LinearLayout.VERTICAL);
            SourceAppCatalog.Option source = new SourceAppCatalog.Option(
                    "com.example.notification.source", "Приложение с длинным названием");
            String[] labels = SourceAppCatalog.labels(Collections.singletonList(source));
            assertTrue(labels[0].contains(source.packageName));
            MaterialAutoCompleteTextView menu = EditorFields.dropdown(context, parent,
                    context.getString(R.string.source_app), labels);
            int width = View.MeasureSpec.makeMeasureSpec(
                    Math.round(280 * context.getResources().getDisplayMetrics().density), View.MeasureSpec.EXACTLY);
            int height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            parent.measure(width, height);
            parent.layout(0, 0, parent.getMeasuredWidth(), parent.getMeasuredHeight());
            assertWrapped(menu, labels[0]);
            TextView row = (TextView) menu.getAdapter().getView(0, null, parent);
            row.measure(width, height);
            row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());
            assertWrapped(row, labels[0]);
        });
    }

    private static void assertWrapped(TextView field, String label) {
        assertEquals(label, field.getText().toString());
        assertTrue(field.getLineCount() > 1);
        assertTrue(field.getLineCount() <= field.getMaxLines());
        for (int i = 0; i < field.getLineCount(); i++)
            assertEquals(0, field.getLayout().getEllipsisCount(i));
    }
}
