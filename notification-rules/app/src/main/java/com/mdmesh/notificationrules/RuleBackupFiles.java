package com.mdmesh.notificationrules;

import android.content.ContentResolver;
import android.net.Uri;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Bounded UTF-8 document I/O for rule backups. */
final class RuleBackupFiles {
    private RuleBackupFiles() { }

    static void write(ContentResolver resolver, Uri uri, List<Rule> rules) throws IOException, JSONException {
        byte[] bytes = RuleBackup.export(rules).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > RuleBackup.MAX_BYTES) throw new IOException("Backup exceeds size limit");
        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Cannot open backup for writing");
            out.write(bytes);
        }
    }

    static List<Rule> read(ContentResolver resolver, Uri uri) throws IOException, JSONException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open backup for reading");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (bytes.size() + count > RuleBackup.MAX_BYTES) throw new IOException("Backup exceeds size limit");
                bytes.write(buffer, 0, count);
            }
        }
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        return RuleBackup.parse(text);
    }
}
