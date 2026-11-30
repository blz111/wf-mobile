package dev.wfassistant.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Date;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;

final class SmtpNotifications {
    enum Event {
        COMPLETED("任务完成"), ERROR("任务出错"), INTERRUPTED("服务异常终止");
        final String title;
        Event(String title) { this.title = title; }
    }

    record Config(boolean enabled, String host, int port, boolean ssl, String user, String password,
                  String from, String to, boolean completed, boolean error, boolean interrupted,
                  boolean logs, boolean screenshot) {
        boolean accepts(Event event) {
            if (!enabled) return false;
            return switch (event) {
                case COMPLETED -> completed;
                case ERROR -> error;
                case INTERRUPTED -> interrupted;
            };
        }

        void validate() throws Exception {
            if (host.isBlank() || host.chars().anyMatch(Character::isWhitespace) || port < 1 || port > 65_535) {
                throw new IllegalArgumentException("请填写 SMTP 服务器和有效端口");
            }
            if (user.isBlank() != password.isBlank()) throw new IllegalArgumentException("账号和授权码请一起填写");
            var sender = new InternetAddress(from, true);
            sender.validate();
            InternetAddress[] recipients = InternetAddress.parse(to, true);
            if (recipients.length == 0) throw new IllegalArgumentException("请填写收件地址");
            for (InternetAddress address : recipients) address.validate();
        }
    }

    static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final String ALIAS = "wf-smtp-credential";
    private static final String TAG = "WarframeSMTP";

    static Config read(Context context) throws Exception {
        SharedPreferences prefs = prefs(context);
        String secret = prefs.getString("password", "");
        return new Config(prefs.getBoolean("enabled", false), prefs.getString("host", ""), prefs.getInt("port", 465),
                prefs.getBoolean("ssl", true), prefs.getString("user", ""), secret.isEmpty() ? "" : decrypt(secret),
                prefs.getString("from", ""), prefs.getString("to", ""), prefs.getBoolean("completed", true),
                prefs.getBoolean("error", true), prefs.getBoolean("interrupted", true),
                prefs.getBoolean("logs", false), prefs.getBoolean("screenshot", false));
    }

    static boolean enabled(Context context) {
        return prefs(context).getBoolean("enabled", false);
    }

    static boolean wants(Context context, Event event) {
        SharedPreferences prefs = prefs(context);
        if (event == null || !prefs.getBoolean("enabled", false)) return false;
        return prefs.getBoolean(switch (event) {
            case COMPLETED -> "completed";
            case ERROR -> "error";
            case INTERRUPTED -> "interrupted";
        }, true);
    }

    static boolean wantsScreenshot(Context context) {
        return wants(context, Event.COMPLETED) && prefs(context).getBoolean("screenshot", false);
    }

    static void save(Context context, Config config) throws Exception {
        if (config.enabled()) config.validate();
        String password = config.password().isEmpty() ? "" : encrypt(config.password());
        prefs(context).edit().putBoolean("enabled", config.enabled()).putString("host", config.host())
                .putInt("port", config.port()).putBoolean("ssl", config.ssl()).putString("user", config.user())
                .putString("password", password).putString("from", config.from()).putString("to", config.to())
                .putBoolean("completed", config.completed()).putBoolean("error", config.error())
                .putBoolean("interrupted", config.interrupted()).putBoolean("logs", config.logs())
                .putBoolean("screenshot", config.screenshot()).apply();
    }

    static void send(Context context, Config config, String title, String content, String log, byte[] screenshot)
            throws Exception {
        config.validate();
        Properties properties = new Properties();
        properties.setProperty("mail.smtp.host", config.host());
        properties.setProperty("mail.smtp.port", String.valueOf(config.port()));
        properties.setProperty("mail.smtp.auth", String.valueOf(!config.user().isEmpty()));
        properties.setProperty("mail.smtp.ssl.enable", String.valueOf(config.ssl()));
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.starttls.enable", String.valueOf(!config.ssl()));
        properties.setProperty("mail.smtp.starttls.required", String.valueOf(!config.ssl()));
        properties.setProperty("mail.smtp.connectiontimeout", "8000");
        properties.setProperty("mail.smtp.timeout", "12000");
        properties.setProperty("mail.smtp.writetimeout", "12000");
        Session session = Session.getInstance(properties);
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(config.from(), true));
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(config.to(), true));
        message.setSubject(context.getString(R.string.app_name) + " · " + title, "UTF-8");
        message.setSentDate(new Date());
        if (log == null && screenshot == null) {
            message.setText(content, "UTF-8");
        } else {
            MimeMultipart parts = new MimeMultipart();
            MimeBodyPart body = new MimeBodyPart();
            body.setText(content, "UTF-8");
            parts.addBodyPart(body);
            if (log != null) parts.addBodyPart(attachment("task.log", "text/plain; charset=UTF-8",
                    log.getBytes(StandardCharsets.UTF_8)));
            if (screenshot != null) parts.addBodyPart(attachment("warframe.png", "image/png", screenshot));
            message.setContent(parts);
        }
        try (Transport transport = session.getTransport("smtp")) {
            transport.connect(config.host(), config.port(), config.user().isEmpty() ? null : config.user(),
                    config.password().isEmpty() ? null : config.password());
            message.saveChanges();
            transport.sendMessage(message, message.getAllRecipients());
        }
    }

    static void deliver(Context context, Event event, String summary, String log, byte[] screenshot, Runnable done) {
        if (!wants(context, event)) {
            if (done != null) done.run();
            return;
        }
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            try {
                Config config = read(app);
                if (config.accepts(event)) {
                    send(app, config, event.title, summary, config.logs() ? log : null,
                            config.screenshot() && event == Event.COMPLETED ? screenshot : null);
                }
            } catch (Exception error) {
                Log.w(TAG, "SMTP delivery failed: " + error.getClass().getSimpleName());
            } finally {
                if (done != null) done.run();
            }
        });
    }

    private static MimeBodyPart attachment(String name, String type, byte[] data) throws Exception {
        MimeBodyPart part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(new ByteArrayDataSource(data, type)));
        part.setFileName(name);
        return part;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("smtp_notifications", Context.MODE_PRIVATE);
    }

    private static synchronized SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey secret) return secret;
        if (!create) throw new IllegalStateException("授权码需要重新填写");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static String encrypt(String password) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        byte[] iv = cipher.getIV();
        byte[] data = cipher.doFinal(password.getBytes(StandardCharsets.UTF_8));
        byte[] combined = Arrays.copyOf(iv, iv.length + data.length);
        System.arraycopy(data, 0, combined, iv.length, data.length);
        return Base64.encodeToString(combined, Base64.NO_WRAP);
    }

    private static String decrypt(String password) throws Exception {
        byte[] data = Base64.decode(password, Base64.NO_WRAP);
        if (data.length <= 12) throw new IllegalArgumentException("授权码需要重新填写");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, data, 0, 12));
        return new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
    }
}
