package io.snens.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends Activity {
    private static final int CAMERA = 10;
    private static final int INK = 0xff172c27;
    private static final int GREEN = 0xff1d6053;
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private final ExecutorService streams = Executors.newCachedThreadPool();
    private LocalStore store;
    private SnensApi api;
    private LinearLayout root;
    private TextView status;
    private String sessionId;
    private String title;
    private int screen;
    private Future<?> subscription;
    private boolean started;
    private String createId;
    private File cameraFile;
    private LinearLayout transcript;
    private TextView live;
    private ScrollView scroll;
    private EditText composer;
    private ImageView preview;
    private Button send;
    private Button camera;
    private String pendingCommand;
    private String pendingText;
    private File pendingPhoto;

    interface Work<T> { T run() throws Exception; }
    interface Result<T> { void receive(T value) throws Exception; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new LocalStore(this);
        try {
            api = store.load();
            if (state != null && state.getString("camera") != null) {
                cameraFile = new File(getFilesDir(), "photos/" + state.getString("camera"));
            }
            if (api == null) pair();
            else if (state != null && state.getString("session") != null) {
                pendingCommand = state.getString("pendingCommand");
                pendingText = state.getString("pendingText");
                sessionId = state.getString("session");
                pendingPhoto = state.getBoolean("pendingPhoto") ? store.photo(api, sessionId) : null;
                chat(sessionId, state.getString("title"));
            } else sessions();
        } catch (Exception e) {
            pair();
            status.setText(error(e));
        }
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        watch();
    }

    @Override protected void onStop() {
        started = false;
        stopWatching();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("session", sessionId);
        state.putString("title", title);
        state.putString("pendingCommand", pendingCommand);
        state.putString("pendingText", pendingText);
        state.putBoolean("pendingPhoto", pendingPhoto != null);
        if (cameraFile != null) state.putString("camera", cameraFile.getName());
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        commands.shutdownNow();
        streams.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (sessionId != null || (api != null && composer == null && status.getTag() == null)) sessions();
        else super.onBackPressed();
    }

    private void reset(String heading) {
        stopWatching();
        screen++;
        root = column();
        root.setPadding(dp(18), dp(12), dp(18), dp(8));
        setContentView(root);
        TextView header = label(heading, 25);
        header.setTypeface(null, Typeface.BOLD);
        root.addView(header);
        status = label("", 13);
        status.setTextColor(GREEN);
        status.setPadding(0, dp(6), 0, dp(8));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        composer = null;
    }

    private void pair() {
        sessionId = null;
        reset("Подключить SNENS");
        ScrollView form = new ScrollView(this);
        LinearLayout fields = column();
        form.addView(fields);
        root.addView(form);
        fields.addView(label("Запустите snens pair на компьютере. Подключённое устройство получает полное управление ядром.", 16));
        EditText address = field("Адрес сервера", true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        EditText code = field("Шестизначный код", true);
        EditText name = field("Имя устройства", true);
        name.setText("Android · " + android.os.Build.MODEL);
        EditText fingerprint = field("Отпечаток SHA-256 для своего сертификата", true);
        CheckBox tunnel = new CheckBox(this);
        tunnel.setText("HTTP через Tailscale или WireGuard");
        fields.addView(address);
        fields.addView(code);
        fields.addView(name);
        fields.addView(fingerprint);
        fields.addView(tunnel);
        if (api != null) {
            address.setText(api.origin);
            fingerprint.setText(api.fingerprint);
            tunnel.setChecked(api.origin.startsWith("http://"));
            fields.addView(button("К сохранённым сессиям", this::sessions));
        }
        Button pair = new Button(this);
        pair.setText("Подключить");
        fields.addView(pair);
        pair.setOnClickListener(v -> {
            String enteredCode = code.getText().toString().trim().replace("-", "");
            if (!enteredCode.matches("[0-9]{6}")) {
                code.setError("Нужно шесть цифр");
                return;
            }
            String server = address.getText().toString();
            String pin = fingerprint.getText().toString();
            String deviceName = name.getText().toString().trim();
            boolean privateTunnel = tunnel.isChecked();
            work(pair, "Подключение…", () -> {
                SnensApi unpaired = new SnensApi(server, pin, privateTunnel, "");
                JSONObject reply = unpaired.claim(enteredCode, deviceName, store.publicKey());
                String token = reply.getString("token");
                if (token.trim().isEmpty()) throw new IllegalStateException("Сервер вернул пустой токен");
                SnensApi paired = new SnensApi(server, pin, privateTunnel, token);
                store.save(paired);
                return paired;
            }, paired -> {
                api = paired;
                sessions();
            });
        });
    }

    private void sessions() {
        sessionId = null;
        pendingCommand = null;
        pendingText = null;
        pendingPhoto = null;
        reset("Сессии SNENS");
        status.setTag("sessions");
        SnensApi connection = api;
        LinearLayout tools = row();
        Button refresh = new Button(this);
        refresh.setText("Обновить");
        Button create = new Button(this);
        create.setText("Новая сессия");
        tools.addView(refresh);
        tools.addView(create);
        root.addView(tools);
        root.addView(button("Подключение", this::pair));
        ScrollView list = new ScrollView(this);
        LinearLayout items = column();
        list.addView(items);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        try {
            showSessions(items, store.list(connection));
        } catch (Exception e) {
            status.setText(error(e));
        }
        Runnable reload = () -> work(refresh, "Обновление…", () -> {
            JSONArray remote = connection.list();
            store.saveList(connection, remote);
            return remote;
        }, remote -> {
            showSessions(items, remote);
            status.setText(connection.origin);
        });
        refresh.setOnClickListener(v -> reload.run());
        create.setOnClickListener(v -> {
            if (createId == null) createId = SnensApi.commandId();
            String commandId = createId;
            work(create, "Создание сессии…", () -> {
                JSONObject session = connection.create(commandId);
                JSONArray saved = store.list(connection);
                JSONArray updated = new JSONArray().put(session);
                for (int i = 0; i < saved.length(); i++) {
                    if (!session.getString("id").equals(saved.getJSONObject(i).getString("id"))) {
                        updated.put(saved.getJSONObject(i));
                    }
                }
                store.saveList(connection, updated);
                return session;
            }, session -> {
                createId = null;
                open(session);
            });
        });
        if (connection.token.isEmpty()) {
            refresh.setEnabled(false);
            create.setEnabled(false);
            status.setText("Офлайн · для доступа к ПК подключите устройство заново");
        } else reload.run();
    }

    private void showSessions(LinearLayout items, JSONArray sessions) throws JSONException {
        items.removeAllViews();
        if (sessions.length() == 0) items.addView(label("Пока нет сессий", 16));
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.getJSONObject(i);
            String name = session.optString("title", session.getString("id"));
            Button item = button(name, () -> open(session));
            item.setAllCaps(false);
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            items.addView(item);
        }
    }

    private void open(JSONObject session) {
        String id = session.optString("id");
        chat(id, session.optString("title", id));
    }

    private void chat(String id, String heading) {
        reset(heading);
        sessionId = id;
        title = heading;
        SnensApi connection = api;
        LinearLayout tools = row();
        tools.addView(button("Сессии", this::sessions));
        Button download = new Button(this);
        download.setText("Скачать офлайн");
        download.setEnabled(!connection.token.isEmpty());
        tools.addView(download);
        Button stop = new Button(this);
        stop.setText("Стоп");
        stop.setEnabled(!connection.token.isEmpty());
        tools.addView(stop);
        for (int i = 0; i < tools.getChildCount(); i++) {
            tools.getChildAt(i).setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        }
        stop.setOnClickListener(v -> work(stop, "Остановка…", () -> connection.stop(id),
                stopped -> status.setText(stopped ? "Запрошена остановка" : "Нет активного запуска")));
        root.addView(tools);

        scroll = new ScrollView(this);
        LinearLayout thread = column();
        transcript = column();
        thread.addView(transcript);
        live = label("", 16);
        live.setPadding(0, dp(4), 0, dp(12));
        live.setVisibility(View.GONE);
        live.setTextIsSelectable(true);
        thread.addView(live);
        scroll.addView(thread);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        preview = new ImageView(this);
        preview.setContentDescription("Фото в черновике");
        preview.setScaleType(ImageView.ScaleType.FIT_START);
        root.addView(preview, new LinearLayout.LayoutParams(-1, dp(84)));
        composer = field("Сообщение", false);
        composer.setText(store.draft(connection, id));
        composer.setMaxLines(5);
        root.addView(composer);
        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                store.saveDraft(connection, id, s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        LinearLayout actions = row();
        camera = button("Камера", this::takePhoto);
        Button remove = button("Убрать фото", () -> {
            if (!composer.isEnabled()) return;
            store.photo(connection, id).delete();
            pendingCommand = null;
            renderPhoto();
        });
        send = button("Отправить", this::send);
        send.setEnabled(!connection.token.isEmpty());
        actions.addView(camera);
        actions.addView(remove);
        actions.addView(send);
        for (int i = 0; i < actions.getChildCount(); i++) {
            actions.getChildAt(i).setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(actions);
        renderPhoto();

        try {
            showHistory(store.history(connection, id));
        } catch (Exception e) {
            status.setText(error(e));
        }

        download.setOnClickListener(v -> work(download, "Загрузка сессии и вложений…", () -> {
            JSONObject history = connection.history(id);
            synchronized (store) {
                JSONObject cached = store.history(connection, id);
                if (history.optLong("cursor") >= cached.optLong("cursor")) {
                    store.saveHistory(connection, id, history);
                }
            }
            store.download(connection, id, history);
            return null;
        }, ignored -> {
            showHistory(store.history(connection, id));
            watch();
            Toast.makeText(this, "Сессия и вложения доступны офлайн", Toast.LENGTH_SHORT).show();
        }));
        watch();
    }

    private void showHistory(JSONObject history) throws JSONException {
        transcript.removeAllViews();
        JSONArray messages = history.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) addMessage(messages.getJSONObject(i));
        }
        setLive(partial(history));
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void addMessage(JSONObject message) throws JSONException {
        String content = message.isNull("content") ? "" : message.optString("content");
        JSONArray parts = message.optJSONArray("parts");
        if (content.isEmpty() && (parts == null || parts.length() == 0)) return;
        String role = message.optString("role");
        String author = switch (role) {
            case "user" -> "Вы";
            case "assistant" -> "SNENS";
            case "tool" -> message.optString("name", "Инструмент");
            default -> role;
        };
        TextView name = label(author, 13);
        name.setTypeface(null, Typeface.BOLD);
        name.setTextColor(GREEN);
        name.setPadding(0, dp(12), 0, dp(3));
        transcript.addView(name);
        if (!content.isEmpty()) {
            TextView body = label(content, 16);
            body.setTextIsSelectable(true);
            transcript.addView(body);
        }
        if (parts == null) return;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.getJSONObject(i);
            String path = part.optString("path");
            if (path.isEmpty()) continue;
            File saved = store.attachment(api, sessionId, path);
            String filename = path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
            if (saved.isFile() && part.optString("mime").startsWith("image/")) {
                ImageView image = new ImageView(this);
                image.setContentDescription(filename);
                image.setScaleType(ImageView.ScaleType.FIT_START);
                image.setImageBitmap(thumbnail(saved));
                transcript.addView(image, new LinearLayout.LayoutParams(-1, dp(180)));
            } else if (saved.isFile()) {
                String mime = part.optString("mime", "application/octet-stream");
                transcript.addView(button(filename, () -> openAttachment(saved, mime)));
            } else {
                transcript.addView(label(filename + " · вложение", 14));
            }
        }
    }

    private static String partial(JSONObject history) {
        JSONArray chunks = history.optJSONArray("partial");
        if (chunks == null) return "";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < chunks.length(); i++) {
            JSONObject chunk = chunks.optJSONObject(i);
            if (chunk != null && "text".equals(chunk.optString("kind"))) text.append(chunk.optString("text"));
        }
        return text.toString();
    }

    private void setLive(String text) {
        live.setText(text);
        live.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void watch() {
        stopWatching();
        if (!started || sessionId == null) return;
        SnensApi connection = api;
        if (connection.token.isEmpty()) {
            status.setText("Офлайн · сохранённая история");
            return;
        }
        String id = sessionId;
        int view = screen;
        final Object observer = new Object();
        live.setTag(observer);
        subscription = streams.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    JSONObject history = connection.history(id);
                    saveObserved(connection, id, history);
                    streamUi(view, observer, () -> showHistory(history));
                    connection.stream(id, history.getLong("cursor"), new SnensApi.Events() {
                        private long sequence = history.optLong("cursor");
                        private final StringBuilder text = new StringBuilder(partial(history));

                        @Override public void opened() {
                            streamUi(view, observer, () -> status.setText("На связи"));
                        }

                        @Override public void receive(JSONObject event) throws Exception {
                            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                            long next = event.getLong("seq");
                            if (next <= sequence) return;
                            sequence = next;
                            switch (event.getString("type")) {
                                case "assistant.delta" -> {
                                    if (!"reasoning".equals(event.optString("kind"))) {
                                        text.append(event.optString("text"));
                                        String visible = text.toString();
                                        streamUi(view, observer, () -> setLive(visible));
                                    }
                                }
                                case "assistant.completed", "run.finished", "message.accepted",
                                        "message.applied", "tool.completed" -> {
                                    JSONObject current = connection.history(id);
                                    saveObserved(connection, id, current);
                                    sequence = Math.max(sequence, current.getLong("cursor"));
                                    text.setLength(0);
                                    text.append(partial(current));
                                    streamUi(view, observer, () -> showHistory(current));
                                }
                                case "run.started" -> streamUi(view, observer,
                                        () -> status.setText("Агент работает…"));
                                default -> { }
                            }
                            if ("run.finished".equals(event.optString("type"))) {
                                String result = event.optString("status");
                                streamUi(view, observer, () -> status.setText(
                                        "ok".equals(result) ? "На связи" : "Агент завершил работу · " + result));
                            }
                        }
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) return;
                    boolean denied = e instanceof SnensApi.HttpError && ((SnensApi.HttpError) e).status == 401;
                    streamUi(view, observer, () -> {
                        status.setText(denied ? "Токен отклонён · подключите устройство заново"
                                : "Нет связи · сохранённая история");
                        if (denied) send.setEnabled(false);
                    });
                    if (denied) return;
                }
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
    }

    private void saveObserved(SnensApi connection, String id, JSONObject history) throws Exception {
        synchronized (store) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            store.saveHistory(connection, id, history);
        }
    }

    private void streamUi(int view, Object observer, WorkUi action) {
        runOnUiThread(() -> {
            if (screen != view || live.getTag() != observer) return;
            try {
                action.run();
            } catch (Exception e) {
                status.setText(error(e));
            }
        });
    }

    interface WorkUi { void run() throws Exception; }

    private void stopWatching() {
        if (live != null) live.setTag(null);
        if (subscription != null) subscription.cancel(true);
        subscription = null;
    }

    private void send() {
        SnensApi connection = api;
        String id = sessionId;
        String text = composer.getText().toString().trim();
        File storedPhoto = store.photo(connection, id);
        File photo = storedPhoto.length() > 0 ? storedPhoto : null;
        if (text.isEmpty() && photo == null) return;
        if (pendingCommand == null || !text.equals(pendingText)
                || !java.util.Objects.equals(photo, pendingPhoto)) {
            pendingCommand = SnensApi.commandId();
            pendingText = text;
            pendingPhoto = photo;
        }
        String command = pendingCommand;
        composer.setEnabled(false);
        camera.setEnabled(false);
        work(send, "Отправка…", () -> {
            connection.send(id, text, photo, command);
            store.saveDraft(connection, id, "");
            if (photo != null) photo.delete();
            return true;
        }, ignored -> {
            pendingCommand = null;
            composer.setText("");
            renderPhoto();
            status.setText("Запрос передан ядру");
        }, () -> {
            composer.setEnabled(true);
            camera.setEnabled(true);
        });
    }

    private void takePhoto() {
        if (!composer.isEnabled()) return;
        File photo = store.photo(api, sessionId);
        if (!photo.getParentFile().isDirectory() && !photo.getParentFile().mkdirs()) {
            status.setText("Не удалось открыть хранилище фото");
            return;
        }
        String temporary = photo.getName().substring(0, 43);
        try {
            cameraFile = new File(photo.getParentFile(), temporary + ".capture.jpg");
            if (cameraFile.exists() && !cameraFile.delete()) throw new java.io.IOException("Фото занято");
            Uri uri = photoUri(cameraFile);
            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            intent.setClipData(ClipData.newRawUri("SNENS photo", uri));
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, CAMERA);
        } catch (Exception e) {
            cameraFile = null;
            status.setText("Не удалось открыть камеру · " + error(e));
        }
    }

    private void openAttachment(File file, String mime) {
        File session = file.getParentFile();
        File profile = session.getParentFile();
        Uri uri = new Uri.Builder().scheme("content").authority(getPackageName() + ".photos")
                .appendPath("attachment").appendPath(profile.getName()).appendPath(session.getName())
                .appendPath(file.getName()).build();
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            status.setText("Нет приложения для открытия этого файла");
        }
    }

    private Uri photoUri(File file) {
        return Uri.parse("content://" + getPackageName() + ".photos/" + file.getName());
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != CAMERA || cameraFile == null) return;
        revokeUriPermission(photoUri(cameraFile), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (resultCode == RESULT_OK && cameraFile.length() > 0 && sessionId != null) {
            if (cameraFile.renameTo(store.photo(api, sessionId))) {
                pendingCommand = null;
                renderPhoto();
            } else status.setText("Не удалось сохранить снимок");
        }
        if (cameraFile.exists()) cameraFile.delete();
        cameraFile = null;
    }

    private void renderPhoto() {
        File file = store.photo(api, sessionId);
        preview.setVisibility(file.length() > 0 ? View.VISIBLE : View.GONE);
        preview.setImageBitmap(file.length() > 0 ? thumbnail(file) : null);
    }

    private static Bitmap thumbnail(File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        int sample = 1;
        while (Math.max(options.outWidth, options.outHeight) / sample > 900) sample *= 2;
        options.inSampleSize = sample;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(file.getPath(), options);
    }

    private <T> void work(Button button, String progress, Work<T> work, Result<T> done) {
        work(button, progress, work, done, () -> {});
    }

    private <T> void work(Button button, String progress, Work<T> work, Result<T> done, Runnable cleanup) {
        int view = screen;
        button.setEnabled(false);
        status.setText(progress);
        commands.execute(() -> {
            try {
                T value = work.run();
                runOnUiThread(() -> {
                    if (screen != view || isDestroyed()) return;
                    button.setEnabled(true);
                    cleanup.run();
                    try {
                        done.receive(value);
                    } catch (Exception e) {
                        status.setText(error(e));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (screen != view || isDestroyed()) return;
                    button.setEnabled(true);
                    cleanup.run();
                    status.setText(error(e));
                });
            }
        });
    }

    private String error(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    private TextView label(String string, int size) {
        TextView view = new TextView(this);
        view.setText(string);
        view.setTextSize(size);
        view.setTextColor(INK);
        return view;
    }

    private EditText field(String hint, boolean singleLine) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setSingleLine(singleLine);
        return field;
    }

    private Button button(String text, Runnable click) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(v -> click.run());
        return button;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
