package cz.davnozdu.mtgaru;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Минимальный HTTP-сервер на 127.0.0.1: страница лаунчера + приём архива с переводом.
 * Никаких зависимостей: ServerSocket + ручной разбор multipart.
 */
public class RuServer {

    public static final String GAME = "com.wizards.mtga";
    private static final int MAX_BODY = 64 * 1024 * 1024;

    private final Context ctx;
    private final PackStore store;
    private final Injector injector;
    private final Module module;
    private final Export export;

    private ServerSocket socket;
    private volatile boolean running = true;
    private int port = -1;
    private final Llm llm;
    private final Translate translate;
    private final Cards cards;
    private final Journal journal;

    private String cachedStatus = null;
    private volatile String exportNotice = null;
    /** Итог скачивания перевода по ссылке. */
    private volatile String syncNotice = null;
    private long cachedStatusAt = 0;

    private volatile String llmNotice = null;
    private volatile java.util.List<String> modelsCache = null;
    private volatile boolean jobRunning = false;
    private volatile String jobNotice = null;
    private volatile String launchNotice = null;

    /**
     * Секрет сессии. Сервер слушает 127.0.0.1, куда может постучаться любое приложение на телефоне
     * и (через DNS rebinding) любой сайт. Поэтому каждый запрос должен нести этот токен:
     * WebView получает его в cookie через /auth, ссылки на скачивание — в параметре t.
     */
    private final String token;
    private static final String COOKIE = "mtgaru";

    public String token() {
        return token;
    }

    /* ---------------- один сервер на процесс: его поднимает и экран, и служба ---------------- */

    private static RuServer shared;

    /**
     * Сервер процесса. Создаётся при первом обращении — из MainActivity или из Fgs, когда
     * система сама перезапускает службу после убийства процесса (тогда же продолжается перевод).
     */
    public static synchronized RuServer obtain(Context c) {
        if (shared == null || shared.port < 0) {
            shared = new RuServer(c);
            shared.start();
            shared.translate.resumeIfInterrupted();
        }
        return shared;
    }

    /** Экран закрыт: гасим сервер, если он ничем не занят (иначе он доработает в службе). */
    public static synchronized void release(RuServer s) {
        // занят работой или в игре показан оригинал (агент спрашивает состояние у сервера) — не гасим
        // кнопке поверх игры (журнал партий) тоже нужен живой сервер
        if (s == null || s != shared || s.isBusy() || GameOpts.showOriginal(s.ctx)
                || (Journal.bubbleOn(s.ctx) && BubbleService.running)) return;
        s.stop();
        shared = null;
        if (Fgs.server == s) Fgs.server = null;
    }

    public int port() {
        return port;
    }

    public boolean isBusy() {
        return translate.state.running || jobRunning;
    }

    public RuServer(Context context) {
        this.ctx = context.getApplicationContext();
        this.store = new PackStore(this.ctx);
        this.injector = new Injector(this.ctx);
        this.module = new Module(this.ctx);
        this.export = new Export(this.ctx);
        this.llm = new Llm(this.ctx);
        this.translate = new Translate(this.ctx, this.store);
        this.cards = new Cards(this.ctx, this.store);
        this.journal = new Journal(this.ctx, this.module, this.cards, this.llm);
        byte[] rnd = new byte[16];
        new java.security.SecureRandom().nextBytes(rnd);
        StringBuilder t = new StringBuilder();
        for (byte x : rnd) t.append(String.format(Locale.US, "%02x", x & 0xff));
        this.token = t.toString();
        Fgs.server = this;

        // после обновления APK в run.js может лежать старый агент — пересобираем в фоне
        Thread rb = new Thread(new Runnable() {
            @Override
            public void run() {
                injector.rebuildIfStale(store);
            }
        });
        rb.setDaemon(true);
        rb.start();

        Updater.startLoop(this.ctx);
    }

    /** Долгие операции — в фоне: страница не должна ждать. */
    private boolean runJob(final String name, final Runnable body) {
        synchronized (this) {
            if (jobRunning) {
                jobNotice = "уже выполняется: " + name;
                return false;
            }
            jobRunning = true;
            jobNotice = name + "…";
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    body.run();
                    jobNotice = name + ": готово";
                } catch (Throwable e) {
                    jobNotice = name + ": " + e.getMessage();
                } finally {
                    jobRunning = false;
                    Fgs.stopIfIdle(ctx);
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return true;
    }

    /** Статус модуля с кэшем на 2 с (файл читается с диска). */
    private String moduleStatus() {
        long now = System.currentTimeMillis();
        if (cachedStatus == null || now - cachedStatusAt > 2000) {
            cachedStatus = module.status();
            cachedStatusAt = now;
        }
        return cachedStatus;
    }

    public int start() {
        for (int p = 8737; p < 8760; p++) {
            try {
                socket = new ServerSocket(p, 16, InetAddress.getByName("127.0.0.1"));
                port = p;
                break;
            } catch (IOException ignored) {
                // порт занят, пробуем следующий
            }
        }
        if (socket == null) return -1;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket s = socket.accept();
                        Thread w = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(s);
                            }
                        });
                        w.setDaemon(true);
                        w.start();
                    } catch (IOException e) {
                        if (running) continue;
                        break;
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return port;
    }

    public void stop() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }

    /* ------------------------------------------------------------------ роутинг */

    private void handle(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = s.getInputStream();
            String head = readHead(in);
            if (head == null) return;

            String[] lines = head.split("\r\n");
            if (lines.length == 0) return;
            String[] first = lines[0].split(" ");
            if (first.length < 2) return;
            String method = first[0];
            String target = first[1];
            String route = target.split("\\?")[0];
            String query = target.indexOf('?') >= 0 ? target.substring(target.indexOf('?') + 1) : "";

            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                            lines[i].substring(c + 1).trim());
                }
            }

            // защита от DNS rebinding: страница должна быть открыта именно по 127.0.0.1/localhost
            String host = headers.get("host");
            if (host == null || !(host.equals("127.0.0.1:" + port) || host.equals("localhost:" + port))) {
                send(s, 403, "text/plain; charset=utf-8", "forbidden host".getBytes(StandardCharsets.UTF_8));
                return;
            }

            Map<String, String> q = parseQuery(query);
            // состояние переключателя «оригинал» для агента в игре: без токена, отдаёт только 0/1
            if ("GET".equals(method) && "/orig".equals(route)) {
                send(s, 200, "text/plain; charset=utf-8",
                        (GameOpts.showOriginal(ctx) ? "1" : "0").getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("GET".equals(method) && "/auth".equals(route)) {
                if (token.equals(q.get("t"))) {
                    // после входа — только на свои страницы журнала (панель поверх игры открывает /journal?live=1)
                    String next = q.get("next");
                    String loc = next != null && next.matches("/journal(\\?live=1)?") ? next : "/";
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 303 See Other\r\nLocation: " + loc + "\r\n"
                            + "Set-Cookie: " + COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } else {
                    send(s, 403, "text/plain; charset=utf-8", "bad token".getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            if (!authorized(headers, q)) {
                send(s, 403, "text/plain; charset=utf-8",
                        "Нет доступа. Откройте интерфейс из приложения MTGA RU.".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("POST".equals(method) && !isLocalOrigin(headers)) {
                send(s, 403, "text/plain; charset=utf-8", "forbidden origin".getBytes(StandardCharsets.UTF_8));
                return;
            }

            long len = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    len = Long.parseLong(cl);
                } catch (NumberFormatException ignored) {
                }
            }
            if (len > MAX_BODY) {
                // не читаем и не режем молча: обрезанный zip дал бы невнятную «ошибку разбора»
                String msg = "Файл слишком большой: " + (len / 1024 / 1024) + " МБ, предел "
                        + (MAX_BODY / 1024 / 1024) + " МБ.";
                // дочитываем тело в никуда, иначе сокет закроется с RST и WebView покажет ошибку сети
                byte[] skip = new byte[65536];
                long left = len;
                while (left > 0) {
                    int n = in.read(skip, 0, (int) Math.min(skip.length, left));
                    if (n < 0) break;
                    left -= n;
                }
                send(s, 413, "text/html; charset=utf-8", page(msg, false).getBytes(StandardCharsets.UTF_8));
                return;
            }
            byte[] body = readBody(in, (int) Math.max(0, len));

            // журнал партий и закладки: /journal и /api/journal/*
            if (journal.handle(s, method, route, q, body)) return;

            if ("GET".equals(method) && "/".equals(route)) {
                // Два независимых словаря доступны с первого запуска; выбор пользователя сохраняется.
                if (!autoMasterTried && (!store.hasDefaultPack("dict-master.zip") || !store.hasDefaultPack("dict-claude.zip"))) {
                    startDefaultPacks();
                }
                send(s, 200, "text/html; charset=utf-8",
                        page(null, query.contains("launched=1"), intOr(q.get("upd"), 0)).getBytes(StandardCharsets.UTF_8));
            } else if ("GET".equals(method) && "/log".equals(route)) {
                send(s, 200, "text/plain; charset=utf-8", injector.readLog().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/upload".equals(route)) {
                upload(s, headers, body);
            } else if ("POST".equals(method) && "/pull".equals(route)) {
                Map<String, String> f = form(body);
                startPull(f.get("url"), f.containsKey("merge") && store.active() != null);
                redirectTo(s, "/?job=1");
            } else if ("GET".equals(method) && "/pack.zip".equals(route)) {
                if (store.active() == null) {
                    send(s, 404, "text/plain; charset=utf-8", "перевод не выбран".getBytes(StandardCharsets.UTF_8));
                } else {
                    java.io.ByteArrayOutputStream zb = new java.io.ByteArrayOutputStream(1 << 20);
                    store.exportActive(zb);
                    sendAttachment(s, "mtga-ru-pack.zip", "application/zip", zb.toByteArray());
                }
            } else if ("POST".equals(method) && "/select".equals(route)) {
                store.setActive(form(body).get("name"));
                redirect(s);
            } else if ("POST".equals(method) && "/module".equals(route)) {
                runJob("файл модуля", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            File z = module.buildZip();
                            exportNotice = "модуль собран: " + z.getAbsolutePath();
                        } catch (Exception e) {
                            exportNotice = "ошибка сборки модуля: " + e.getMessage();
                        }
                    }
                });
                redirectTo(s, "/?job=1");
            } else if ("GET".equals(method) && "/module.zip".equals(route)) {
                File z = new File(module.ext(), Module.ZIP);
                if (z.exists()) sendAttachment(s, Module.ZIP, "application/zip", readAll(z));
                else send(s, 404, "text/plain; charset=utf-8", "нет файла".getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/export".equals(route)) {
                runJob("архив для перевода", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            exportNotice = "собрано: " + export.build(store, translate.doFlavor);
                        } catch (Exception e) {
                            exportNotice = "ошибка экспорта: " + e.getMessage();
                        }
                    }
                });
                redirectTo(s, "/?job=1");
            } else if ("POST".equals(method) && "/update".equals(route)) {
                Map<String, String> f = form(body);
                translate.setScope(f.containsKey("kind_ui"), f.containsKey("kind_names"),
                        f.containsKey("kind_texts"), f.containsKey("kind_flavor"));
                if (f.get("threads") != null) translate.setThreads(intOr(f.get("threads"), 1));
                boolean scratch = "fresh".equals(f.get("scope"));
                if (!translate.state.running) {
                    if (!translate.start(scratch)) llmNotice = translate.state.error;
                }
                redirectTo(s, "/");
            } else if ("POST".equals(method) && "/update_stop".equals(route)) {
                translate.stop();
                redirectTo(s, "/");
            } else if ("GET".equals(method) && "/update.json".equals(route)) {
                send(s, 200, "application/json; charset=utf-8",
                        translate.statusJson().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/llm_save".equals(route)) {
                saveLlmFromForm(form(body));
                llmNotice = "настройки сохранены";
                redirectTo(s, "/?llm=1");
            } else if ("POST".equals(method) && "/llm_models".equals(route)) {
                Map<String, String> f = form(body);
                if (f.get("base") != null) saveLlmFromForm(f);
                modelsCache = null;
                runJob("список моделей", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            modelsCache = llm.models();
                            llm.saveModels(modelsCache);
                            llmNotice = "моделей: " + modelsCache.size();
                        } catch (Exception e) {
                            llmNotice = "не удалось получить список: " + e.getMessage();
                        }
                    }
                });
                redirectTo(s, "/?llm=1");
            } else if ("POST".equals(method) && "/llm_test".equals(route)) {
                saveLlmFromForm(form(body));
                runJob("проверка связи", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String a = llm.chat("Отвечай одним словом.", "Скажи: работает", 512);
                            llmNotice = "связь есть, ответ: " + a.trim();
                        } catch (Exception e) {
                            llmNotice = "ошибка связи: " + e.getMessage();
                        }
                    }
                });
                redirectTo(s, "/?llm=1");
            } else if ("GET".equals(method) && "/export.zip".equals(route)) {
                File zf = export.zipFile();
                if (zf.exists()) {
                    sendAttachment(s, Export.ZIP_NAME, "application/zip", readAll(zf));
                } else {
                    send(s, 404, "text/plain; charset=utf-8", "нет архива".getBytes(StandardCharsets.UTF_8));
                }
            } else if ("POST".equals(method) && "/validate".equals(route)) {
                runJob("проверка перевода", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            java.util.Map<String, String> kinds = export.kindIndex();
                            org.json.JSONObject o = new org.json.JSONObject(store.activeJson());
                            java.util.Map<String, String> pairs = new java.util.LinkedHashMap<String, String>();
                            java.util.Iterator<String> it = o.keys();
                            while (it.hasNext()) {
                                String k = it.next();
                                pairs.put(k, o.optString(k, ""));
                            }
                            Rules.Report rep = new Rules.Report();
                            rep.total = pairs.size();
                            int n = 0;
                            for (java.util.Map.Entry<String, String> e : pairs.entrySet()) {
                                String kind = kinds.get(e.getKey());
                                if (kind == null) kind = "ui";
                                Rules.Verdict v = Rules.check(kind + ":" + (n++), e.getKey(), e.getValue());
                                if (v.ok) rep.ok++;
                                else {
                                    Integer was = rep.reasons.get(v.reason);
                                    rep.reasons.put(v.reason, was == null ? 1 : was + 1);
                                    if (rep.samples.size() < 5) {
                                        rep.samples.add(e.getKey() + " → " + e.getValue() + " (" + v.reason + ")");
                                    }
                                }
                            }
                            exportNotice = "проверка активного перевода: " + rep.text();
                        } catch (Exception e) {
                            exportNotice = "проверка не удалась: " + e.getMessage();
                        }
                    }
                });
                redirectTo(s, "/?job=1");
            } else if ("GET".equals(method) && "/cards".equals(route)) {
                send(s, 200, "text/html; charset=utf-8",
                        pageCards(q, null).getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/pair_save".equals(route)) {
                Map<String, String> f = form(body);
                String msg;
                try {
                    msg = store.putPair(f.get("en"), f.get("ru"), f.get("kind"));
                } catch (Exception e) {
                    msg = "ошибка: " + e.getMessage();
                }
                redirectTo(s, "/cards?q=" + urlEncode(f.get("q")) + "&grp=" + urlEncode(f.get("grp"))
                        + "&msg=" + urlEncode(msg));
            } else if ("POST".equals(method) && "/pair_del".equals(route)) {
                Map<String, String> f = form(body);
                String msg;
                try {
                    msg = store.removePair(f.get("en"));
                } catch (Exception e) {
                    msg = "ошибка: " + e.getMessage();
                }
                redirectTo(s, "/cards?q=" + urlEncode(f.get("q")) + "&grp=" + urlEncode(f.get("grp"))
                        + "&msg=" + urlEncode(msg));
            } else if ("POST".equals(method) && "/delete".equals(route)) {
                store.delete(form(body).get("name"));
                redirect(s);
            } else if ("POST".equals(method) && "/app_update".equals(route)) {
                Updater.checkNow(ctx);
                redirectTo(s, "/?upd=1");
            } else if ("POST".equals(method) && "/game_opts".equals(route)) {
                Map<String, String> f = form(body);
                GameOpts.set(ctx, f.containsKey("marquee"), f.containsKey("original"));
                injector.rebuild(store);        // настройки живут в run.js
                Fgs.stopIfIdle(ctx);
                redirect(s);
            } else if ("POST".equals(method) && "/orig_toggle".equals(route)) {
                boolean on = !GameOpts.showOriginal(ctx);
                GameOpts.setShowOriginal(ctx, on);
                if (on) Fgs.start(ctx);
                else Fgs.stopIfIdle(ctx);
                redirect(s);
            } else if ("POST".equals(method) && "/launch".equals(route)) {
                launchNotice = injector.launchWithActive(store);
                redirectTo(s, "/?launched=1");
            } else {
                send(s, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            // тихо: интерфейс не должен падать из-за одного кривого запроса
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void upload(Socket s, Map<String, String> headers, byte[] body) throws IOException {
        String ct = headers.get("content-type");
        if (ct == null) {
            send(s, 400, "text/plain; charset=utf-8", "no content-type".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String message = "файл не найден в форме";
        List<Part> parts = multipart(ct, body);
        boolean merge = false;
        Part filePart = null;
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            if ("merge".equals(p.name) && p.data != null) {
                String v = new String(p.data, StandardCharsets.UTF_8).trim();
                merge = !v.isEmpty() && !"0".equals(v) && !"false".equalsIgnoreCase(v);
            } else if (p.filename != null && !p.filename.isEmpty() && p.data != null && p.data.length > 0) {
                filePart = p;
            }
        }
        if (filePart != null) {
            try {
                boolean doMerge = merge && store.active() != null;
                PackStore.Info info = store.save(filePart.filename, filePart.data, doMerge);
                store.setActive(info.slug);
                cachedStatus = null;
                message = (doMerge ? "дополнено: " : "загружено: ") + info.name + " — всего " + info.pairs + " пар"
                        + (info.rejected > 0 ? ", отклонено валидатором " + info.rejected : "");
                if (info.rejected > 0) message = message + "\n" + info.report;
            } catch (Exception e) {
                message = "ошибка разбора: " + e.getMessage();
            }
        }
        send(s, 200, "text/html; charset=utf-8",
                page(message, false).getBytes(StandardCharsets.UTF_8));
    }

    /* --------------------------------------------------------------- HTML-страница */

    private static int intOr(String s, int def) {
        try {
            return s == null ? def : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private String page(String notice, boolean launched) {
        return page(notice, launched, 0);
    }

    /** @param upd >0 — идёт ручная проверка обновления: страница перезагружается до 20 раз. */
    private String page(String notice, boolean launched, int upd) {
        String active = store.active();
        StringBuilder b = new StringBuilder();
        b.append("<!doctype html><html lang=ru><head><meta charset=utf-8>");
        b.append("<meta name=viewport content='width=device-width,initial-scale=1'>");
        b.append("<title>MTGA RU</title><style>");
        b.append("*{box-sizing:border-box}html{-webkit-text-size-adjust:100%;text-size-adjust:100%}");
        b.append("body{background:#101010;color:#e8e8e8;font:15px/1.45 -apple-system,Roboto,sans-serif;margin:0 auto;padding:16px;max-width:820px;overflow-wrap:anywhere}");
        b.append("h1{font-size:19px;margin:0 0 4px}h2{font-size:15px;margin:24px 0 8px;color:#cfeee0}");
        b.append(".muted{color:#8d8d8d;font-size:13px}");
        b.append("button,input[type=file]{font:inherit}input[type=file]{max-width:100%}");
        b.append("button{background:linear-gradient(180deg,#3aa76d,#2b7d4f);color:#fff;border:0;border-radius:12px;"
                + "padding:12px 18px;font:600 15px/1.15 -apple-system,Roboto,sans-serif;letter-spacing:.2px;cursor:pointer;"
                + "box-shadow:0 2px 0 #1d5a38,0 6px 16px rgba(0,0,0,.35);transition:transform .07s ease,box-shadow .07s ease,filter .12s}");
        b.append("button:hover{filter:brightness(1.06)}");
        b.append("button:active{transform:translateY(2px);box-shadow:0 0 0 #1d5a38,0 2px 8px rgba(0,0,0,.3)}");
        b.append("button.big{display:block;width:100%;padding:19px;font-size:17px;border-radius:16px;margin:6px 0 0}");
        b.append("button.gray{background:linear-gradient(180deg,#3d3d3d,#2b2b2b);box-shadow:0 2px 0 #1a1a1a,0 6px 16px rgba(0,0,0,.3)}");
        b.append("button.red{background:linear-gradient(180deg,#c04a4a,#8f2f2f);box-shadow:0 2px 0 #5e1d1d,0 6px 16px rgba(0,0,0,.3)}");
        b.append("button:disabled{filter:grayscale(.7) brightness(.7);box-shadow:none;cursor:default}");
        b.append(".card{background:linear-gradient(180deg,#1e1e1e,#181818);border:1px solid #2c2c2c;border-radius:14px;"
                + "padding:14px;margin:12px 0;box-shadow:0 1px 0 rgba(255,255,255,.04) inset,0 8px 20px rgba(0,0,0,.25)}");
        b.append("h2{display:flex;align-items:center;gap:8px}h2:before{content:'';width:4px;height:16px;border-radius:2px;"
                + "background:linear-gradient(180deg,#3aa76d,#2b7d4f)}");
        b.append("pre{background:#0b0b0b;border:1px solid #2a2a2a;border-radius:8px;padding:10px;white-space:pre-wrap;font-size:12px;max-height:320px;overflow:auto}");
        b.append("table{width:100%;border-collapse:collapse;table-layout:fixed}td{padding:6px 4px;border-bottom:1px solid #242424;vertical-align:top;word-break:break-word}");
        b.append(".ok{color:#7ec97e}.warn{color:#e0b050}");
        b.append("code{background:#0b0b0b;padding:1px 4px;border-radius:4px;font-size:13px;word-break:break-all}");
        b.append(".row{display:flex;flex-wrap:wrap;gap:6px;align-items:center}");
        b.append("td.act{text-align:right;white-space:normal;width:46%}");
        b.append("textarea,input[type=text],input[type=password],select{width:100%;background:#0b0b0b;color:#e8e8e8;border:1px solid #2a2a2a;border-radius:8px;padding:9px;font:inherit}");
        b.append("textarea{min-height:180px;font-size:13px;line-height:1.4}");
        b.append("label{display:block;margin:10px 0 4px;font-size:13px;color:#9fd}");
        b.append(".bar{height:6px;background:#222;border-radius:3px;overflow:hidden;margin:8px 0}");
        b.append(".bar i{display:block;height:100%;background:#2f7d4f;width:0}");
        b.append("@media(max-width:520px){body{padding:12px}h1{font-size:17px}h2{font-size:14px}");
        b.append("td.act{width:100%;text-align:left}tr{display:block;border-bottom:1px solid #242424}td{display:block;border:0}}");
        b.append("</style></head><body>");

        b.append("<h1>MTG Arena — русский перевод</h1>");
        b.append("<div class=muted>Патчи накладываются в памяти. Файлы игры не изменяются, язык клиента остаётся en-US.</div>");

        /* --- главное: одна кнопка --- */
        PackStore.Info act = active == null ? null : store.info(active);
        b.append("<div class=card>");
        if (act == null) {
            b.append("<b>Перевод не выбран.</b><div class=muted>Загрузите архив ниже — это делается один раз.</div>");
            b.append("<form method=post action=/launch><button class=big style='background:#333' disabled>Запустить игру</button></form>");
        } else {
            b.append("<div class=muted style='margin-bottom:6px'>Активный перевод: <b>")
                    .append(esc(act.name)).append("</b> · ").append(act.pairs).append(" пар</div>");
            b.append("<form method=post action=/launch><button class=big>▶ Запустить игру с переводом</button></form>");
            if (launched && launchNotice != null) {
                // сообщение прямо под кнопкой: раньше оно уходило в самый низ страницы
                boolean okLaunch = launchNotice.startsWith("Игра запускается");
                b.append("<div class='").append(okLaunch ? "ok" : "warn").append("' style='margin-top:8px'>")
                        .append(esc(launchNotice)).append("</div>");
            }
            b.append("<div class=muted style='margin-top:8px'>Модуль KernelSU подключает перевод при старте процесса игры. Если MTG Arena уже открыта без перевода — закройте её полностью и запустите снова.</div>");
        }
        b.append("</div>");

        /* --- журнал партий --- */
        b.append("<a href=/journal style='text-decoration:none'><button type=button class='big gray'>📖 Журнал партий и закладки</button></a>");
        b.append("<div class=muted style='margin:6px 2px 0'>Партии по ходам с картинками карт, закладки карт соперника, заметки, колоды, разбор нейросетью по запросу. ")
                .append("Только то, что видно в игре; лог пишет модуль KernelSU, если включить запись в журнале.</div>");

        /* --- поведение перевода в игре --- */
        boolean optMarq = GameOpts.marquee(ctx), optOrig = GameOpts.original(ctx);
        b.append("<h2>В игре</h2><div class=card>");
        b.append("<form method=post action=/game_opts>");
        b.append("<label><input type=checkbox name=marquee").append(optMarq ? " checked" : "")
                .append("> Листать длинный текст</label>");
        b.append("<div class=muted style='margin-bottom:8px'>Если перевод не влез даже уменьшенным шрифтом, ")
                .append("поле показывает его частями и переключает часть раз в 3 секунды.</div>");
        b.append("<label><input type=checkbox name=original").append(optOrig ? " checked" : "")
                .append("> Переключатель «русский ↔ оригинал»</label>");
        b.append("<div class=muted style='margin-bottom:8px'>Добавьте в шторку плитку «MTGA: оригинал» ")
                .append("(шторка → карандаш → перетащить плитку). Нажатие переключает игру на английский и обратно; ")
                .append("текст на экране меняется при следующей перерисовке — откройте карту крупно или смените экран.</div>");
        b.append("<button class=gray>Сохранить</button>");
        b.append("<div class=muted style='margin-top:6px'>Действует со следующего запуска игры. По умолчанию всё выключено.</div>");
        b.append("</form>");
        if (optOrig) {
            boolean showing = GameOpts.showOriginal(ctx);
            b.append("<form method=post action=/orig_toggle style='margin-top:10px'><button>")
                    .append(showing ? "Вернуть русский" : "Показать оригинал").append("</button></form>");
            if (showing) b.append("<div class=warn style='margin-top:6px'>Сейчас в игре показан оригинал.</div>");
        }
        b.append("</div>");

        /* --- обновление перевода одной кнопкой --- */
        Translate.State ts = translate.state;
        b.append("<h2>Обновить перевод</h2><div class=card>");
        b.append("<div class=muted style='margin-bottom:8px'>Вышло обновление игры — нажмите одну кнопку. ")
                .append("Приложение попросит модуль заново скопировать базы, найдёт новые строки, переведёт их через нейросеть, ")
                .append("соберёт архив вместе со старым переводом и сделает его активным. Компьютер не нужен.</div>");
        b.append("<form method=post action=/update>");
        b.append("<div class=row style='margin-bottom:8px'>");
        b.append("<label style='margin:0'><input type=checkbox name=kind_ui")
                .append(translate.doUi ? " checked" : "").append("> интерфейс (меню)</label>");
        b.append("<label style='margin:0'><input type=checkbox name=kind_names")
                .append(translate.doNames ? " checked" : "").append("> названия карт</label>");
        b.append("<label style='margin:0'><input type=checkbox name=kind_texts")
                .append(translate.doTexts ? " checked" : "").append("> описания карт</label>");
        b.append("<label style='margin:0'><input type=checkbox name=kind_flavor")
                .append(translate.doFlavor ? " checked" : "").append("> художественный текст (цитаты)</label>");
        b.append("</div>");
        b.append("<div class=muted style='margin-bottom:8px'>Интерфейс, названия и описания отмечены по умолчанию. ")
                .append("Художественные цитаты на картах — около трети всех текстов, на игру не влияют; включайте, если нужны.</div>");
        b.append("<label style='margin:0 0 4px'>Потоков перевода</label><select name=threads style='margin-bottom:4px'>");
        for (int n = 1; n <= Translate.MAX_THREADS; n++) {
            b.append("<option value=").append(n).append(translate.threads == n ? " selected" : "").append(">")
                    .append(n).append(n == 1 ? " (по умолчанию)" : "").append("</option>");
        }
        b.append("</select><div class=muted style='margin-bottom:8px'>Больше потоков — быстрее, но провайдер чаще ")
                .append("отвечает ошибкой лимита. Применяется к следующему запуску перевода.</div>");
        if (ts.running) {
            b.append("<button class=big style='background:#7d2f2f' formaction=/update_stop>Остановить</button>");
        } else {
            b.append("<button class=big name=scope value=incremental>⇩ Перевести новое</button>");
            b.append("<button class=big style='background:linear-gradient(180deg,#3d3d3d,#2b2b2b);margin-top:8px' name=scope value=fresh>↻ Перевести всё с нуля</button>");
            b.append("<div class=muted style='margin-top:6px'>«Перевести новое» — только строки, которых нет в текущем переводе ")
                    .append("(так делается после обновления игры). «С нуля» — заново весь текст баз, старый перевод не используется.</div>");
        }
        b.append("</form>");
        b.append("<div id=ph class=muted style='margin-top:10px'>").append(esc(ts.phase)).append("</div>");
        b.append("<div class=bar><i id=pb style='width:").append(ts.total > 0 ? (100 * ts.done / ts.total) : 0).append("%'></i></div>");
        b.append("<div id=pc class=muted>");
        if (ts.total > 0) b.append("переведено ").append(ts.done).append(" из ").append(ts.total);
        b.append("</div>");
        if (ts.error != null && !ts.error.isEmpty()) b.append("<div class=warn>").append(esc(ts.error)).append("</div>");
        if (ts.pack != null && !ts.pack.isEmpty()) b.append("<div class=ok>активный перевод: ").append(esc(ts.pack)).append("</div>");
        b.append("<details class=muted style='margin-top:8px'><summary>лог перевода</summary><pre id=pl>")
                .append(esc(translate.logText())).append("</pre></details>");
        b.append("</div>");

        /* --- нейросеть --- */
        b.append("<h2>Нейросеть</h2><div class=card>");
        b.append("<div class=muted>DeepSeek, Ollama Cloud или любой сервер, совместимый с OpenAI. Ключ хранится только в приложении.</div>");
        if (llmNotice != null) b.append("<div class=ok style='margin-top:6px'>").append(esc(llmNotice)).append("</div>");
        b.append("<form method=post action=/llm_save>");
        b.append("<label>Провайдер</label><select name=preset onchange=\"preset(this.value)\">");
        String baseNow = llm.base();
        b.append("<option value='").append(Llm.DEEPSEEK).append("'").append(Llm.DEEPSEEK.equals(baseNow) ? " selected" : "").append(">DeepSeek</option>");
        b.append("<option value='").append(Llm.OLLAMA).append("'").append(Llm.OLLAMA.equals(baseNow) ? " selected" : "").append(">Ollama Cloud</option>");
        b.append("<option value=''").append(!Llm.DEEPSEEK.equals(baseNow) && !Llm.OLLAMA.equals(baseNow) ? " selected" : "").append(">Свой OpenAI-совместимый</option>");
        b.append("</select>");
        b.append("<label>Адрес API (базовый, до /chat/completions)</label>");
        b.append("<input type=text name=base id=base value='").append(esc(baseNow)).append("' placeholder='https://api.deepseek.com/v1'>");
        // ключ в страницу не выводим: пустое поле при сохранении = оставить прежний
        b.append("<label>Ключ</label><input type=password name=key value='' autocomplete=off placeholder='")
                .append(llm.key().isEmpty() ? "sk-…" : "ключ сохранён — оставьте пустым, чтобы не менять").append("'>");
        b.append("<label>Модель</label>");
        java.util.List<String> modelList = modelsCache == null ? llm.savedModels() : modelsCache;
        if (modelList != null && !modelList.isEmpty()) {
            b.append("<select name=model>");
            for (int i = 0; i < modelList.size(); i++) {
                b.append("<option").append(modelList.get(i).equals(llm.model()) ? " selected" : "").append(">")
                        .append(esc(modelList.get(i))).append("</option>");
            }
            b.append("</select>");
            b.append("<div class=muted style='margin-top:4px'>или впишите вручную:</div>");
            b.append("<input type=text name=model_custom placeholder='например deepseek-chat'>");
        } else {
            b.append("<input type=text name=model value='").append(esc(llm.model())).append("' placeholder='deepseek-chat'>");
            b.append("<div class=muted style='margin-top:4px'>Кнопка «Считать модели» заменит это поле списком с сервера.</div>");
        }
        b.append("<label>Температура</label><input type=text name=temp value='").append(llm.temperature()).append("'>");
        b.append("<label>Промт (правила перевода и рамка карты)</label>");
        b.append("<textarea name=prompt>").append(esc(llm.prompt())).append("</textarea>");
        b.append("<div class=row style='margin-top:10px'><button>Сохранить</button>");
        b.append("<button formaction=/llm_models>Считать модели</button>");
        b.append("<button formaction=/llm_test>Проверить связь</button></div>");
        b.append("</form></div>");

        /* --- модуль KernelSU --- */
        String ms = moduleStatus();
        b.append("<h2>Модуль KernelSU</h2><div class=card>");
        boolean ok = !"не установлен".equals(ms);
        b.append(ok ? "<b class=ok>Модуль установлен:</b> " + esc(ms)
                    : "<b>Модуль не установлен.</b> Без него перевод не подключится: root есть только у модуля, приложение ничего не запрашивает.");
        b.append("<div class=muted style='margin:8px 0'>Установка один раз: KernelSU Manager → Модули → Установить из файла → ");
        b.append("выбрать <code>").append(esc(module.ext().getAbsolutePath() + "/" + Module.ZIP)).append("</code>, затем перезагрузка.</div>");
        b.append("<form method=post action=/module style='display:inline'><button>Собрать файл модуля</button></form> ");
        if (new File(module.ext(), Module.ZIP).exists()) {
            b.append("<a href='/module.zip?t=").append(token).append("' style='color:#7ec97e'>скачать zip</a>");
        }
        b.append("</div>");

        if (jobNotice != null && !jobNotice.isEmpty()) {
            b.append("<div class='card muted'>").append(esc(jobNotice)).append("</div>");
        }
        if (notice != null) {
            b.append("<div class='card ok'>").append(esc(notice)).append("</div>");
        }

        /* --- обновление самого лаунчера --- */
        b.append("<h2>Обновление приложения</h2><div class=card>");
        b.append("<div class=muted>Версия ").append(esc(Updater.currentName(ctx))).append(" (")
                .append(Updater.currentCode(ctx)).append("). Новые версии из GitHub Releases ")
                .append("проверяются раз в 6 часов и ставятся сами: через модуль KernelSU — молча, ")
                .append("без модуля — системным установщиком.</div>");
        String un = Updater.notice();
        if (un != null) b.append("<div class=ok style='margin-top:6px'>").append(esc(un)).append("</div>");
        b.append("<form method=post action=/app_update style='margin-top:8px'><button class=gray>Проверить сейчас</button></form>");
        b.append("</div>");

        /* --- загрузка перевода --- */
        b.append("<h2>Загрузить перевод</h2>");
        b.append("<form method=post action=/upload enctype=multipart/form-data>");
        b.append("<div class=card><input type=file name=pack accept='.zip,.txt,.json,application/zip,text/plain,application/json'>");
        b.append("<div class=muted style='margin:8px 0'>zip с <code>Text/*.txt</code> (или <code>.json</code>) либо один <code>.txt</code> в формате «английский=русский»</div>");
        if (act != null) {
            b.append("<label style='margin:6px 0 10px'><input type=checkbox name=merge value=1 checked> Дополнить текущий перевод (сохранить старые пары и добавить новые поверх)</label>");
        }
        b.append("<button>Загрузить</button></div></form>");

        /* --- перевод по ссылке и выгрузка --- */
        b.append("<h2>Словари проекта</h2><div class=card><div class=muted style='margin-bottom:8px'>Готовые словари из GitHub Releases. ")
                .append("Скачанный словарь становится активным; оба остаются в списке переводов, между ними можно переключаться.</div>")
                .append("<div class=row>")
                .append("<form method=post action=/pull style='margin:0'><input type=hidden name=url value=\"").append(esc(PackStore.DEFAULT_SYNC_URL))
                .append("\"><button>☁ Мастер-словарь (dict-master)</button></form>")
                .append("<form method=post action=/pull style='margin:0'><input type=hidden name=url value=\"").append(esc(PackStore.CLAUDE_SYNC_URL))
                .append("\"><button class=gray>☁ Словарь от Claude (dict-claude)</button></form>")
                .append("</div></div>");

        b.append("<h2>Перевод по ссылке</h2><form method=post action=/pull><div class=card>");
        b.append("<div class=muted style='margin-bottom:6px'>По умолчанию — мастер-словарь проекта из GitHub Releases. ")
                .append("Подойдёт и своя ссылка на zip / txt / json (свой сервер, ПК в локальной сети).</div>");
        b.append("<input type=text name=url value=\"").append(esc(store.syncUrl())).append("\">");
        if (act != null) {
            b.append("<label style='margin:6px 0 10px'><input type=checkbox name=merge value=1> Дополнить текущий перевод (без галочки — заменить)</label>");
        }
        b.append("<div class=row style='margin-top:8px'><button>Скачать и применить</button></div>");
        if (syncNotice != null) b.append("<div class=ok style='margin-top:8px;white-space:pre-wrap'>").append(esc(syncNotice)).append("</div>");
        b.append("</div></form>");
        if (act != null) {
            b.append("<div class=card><div class=muted>Активный перевод одним архивом: <code>pack.json</code> (SteamOS / macOS / Windows) ")
                    .append("и <code>Text/mtga-ru-full.txt</code> (Android, BepInEx).</div>")
                    .append("<div class=row style='margin-top:8px'><a href='/pack.zip?t=").append(token)
                    .append("'><button type=button>Выгрузить активный перевод</button></a></div></div>");
        }

        b.append("<h2>Правка карт</h2><div class=card><div class=muted>Поиск по английскому или русскому названию, ")
                .append("правка названия и текста правил вручную.</div>")
                .append("<form action=/cards method=get><input type=text name=q placeholder='например: Bolt или Молния'>")
                .append("<div class=row style='margin-top:8px'><button>Искать карту</button></div></form></div>");

        b.append("<h2>Проверка</h2><div class=card><div class=muted>Прогоняет активный перевод через валидатор: ")
                .append("плейсхолдеры, теги, символы маны, рамка карты, кириллица.</div>")
                .append("<form method=post action=/validate><button>Проверить активный перевод</button></form></div>");

        List<PackStore.Info> packs = store.list();
        if (!packs.isEmpty()) {
            b.append("<h2>Переводы на устройстве</h2><div class=card><table>");
            for (int i = 0; i < packs.size(); i++) {
                PackStore.Info p = packs.get(i);
                boolean isActive = act != null && act.slug.equals(p.slug);
                b.append("<tr><td>");
                if (isActive) b.append("<span style=\"color:#e0c050\">★</span> ");
                b.append("<b>").append(esc(p.name)).append("</b>");
                if (isActive) b.append(" <span class=ok>· по умолчанию</span>");
                b.append("<div class=muted>").append(p.pairs).append(" пар")
                        .append(p.rejected > 0 ? " · отклонено " + p.rejected : "").append(" · ")
                        .append(p.kbytes()).append(" КБ · ").append(dateStr(p.time)).append("</div></td><td class=act>");
                if (!isActive) {
                    b.append("<form method=post action=/select style='display:inline'>");
                    b.append("<input type=hidden name=name value='").append(esc(p.slug)).append("'>");
                    b.append("<button class=gray>Выбрать</button></form>");
                }
                b.append("<form method=post action=/delete style='display:inline'>");
                b.append("<input type=hidden name=name value='").append(esc(p.slug)).append("'>");
                b.append("<button class=red>Удалить</button></form>");
                b.append("</td></tr>");
            }
            b.append("</table></div>");
        }

        /* --- экспорт непереведённого --- */
        b.append("<h2>Собрать непереведённое</h2><div class=card>");
        b.append("<div class=muted>Выгружает zip: <code>strings.json</code> со строками, которых нет в переводе, "
                + "<code>INSTRUCTIONS.md</code> с заданием для любой LLM и <code>glossary.tsv</code> с уже переведёнными "
                + "терминами. Ответ LLM — обычный zip с <code>Text/*.txt</code>, импортируется кнопкой ниже.</div>");
        b.append("<form method=post action=/export><button>Собрать архив для перевода</button></form>");
        File zf = export.zipFile();
        if (zf.exists()) {
            b.append("<div class=ok style='margin-top:8px'>Готов archive: ").append(esc(zf.getAbsolutePath()))
                    .append(" · ").append(zf.length() / 1024).append(" КБ · <a style='color:#7ec97e' href='/export.zip?t=").append(token).append("'>скачать</a></div>");
        }
        if (exportNotice != null) {
            b.append("<div class=ok>").append(esc(exportNotice)).append("</div>");
        }
        b.append("</div>");

        /* --- лог --- */
        b.append("<h2>Лог модуля</h2><pre id=alog>").append(esc(injector.readLog())).append("</pre>");
        b.append("<div class=muted>Приложению root не нужен: перевод подключает модуль KernelSU ")
                .append("(root есть только у него). Лог пишет модуль.</div>");
        b.append("<script>");
        b.append("function preset(v){if(v){document.getElementById('base').value=v;}}");
        b.append("var wasRunning=").append(ts.running ? "true" : "false").append(";");
        b.append("function poll(){fetch('/update.json',{cache:'no-store'}).then(function(r){return r.json()}).then(function(s){");
        b.append("var ph=document.getElementById('ph'),pb=document.getElementById('pb'),pc=document.getElementById('pc'),pl=document.getElementById('pl');");
        b.append("if(ph)ph.textContent=s.phase;");
        b.append("if(pb)pb.style.width=(s.total>0?Math.round(100*s.done/s.total):0)+'%';");
        b.append("if(pc)pc.textContent=s.total>0?('переведено '+s.done+' из '+s.total+(s.failed?', пропущено '+s.failed:'')):'';");
        b.append("if(pl)pl.textContent=s.log;");
        b.append("if(wasRunning&&!s.running){location.reload();return;}");
        b.append("wasRunning=!!s.running;");
        b.append("if(s.running)setTimeout(poll,2500);");
        b.append("}).catch(function(){if(wasRunning)setTimeout(poll,4000);});}");
        b.append("if(wasRunning)setTimeout(poll,2500);");
        if (jobRunning) b.append("setTimeout(function(){location.replace('/')},3000);");
        if (upd > 0 && upd < 20) {
            b.append("setTimeout(function(){location.replace('/?upd=").append(upd + 1).append("')},3000);");
        } else if (upd >= 20) {
            b.append("history.replaceState(null,'','/');");
        }
        if (launched) {
            // после запуска игры минуту подтягиваем лог модуля, не перезагружая страницу (формы не сбрасываются)
            b.append("history.replaceState(null,'','/');");
            b.append("(function(n){function f(){fetch('/log',{cache:'no-store'}).then(function(r){return r.text()})")
                    .append(".then(function(t){var e=document.getElementById('alog');if(e)e.textContent=t;});")
                    .append("if(--n>0)setTimeout(f,4000);}setTimeout(f,4000);})(15);");
        }
        b.append("</script>");
        b.append("</body></html>");
        return b.toString();
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** Страница поиска и правки карт. */
    private String pageCards(Map<String, String> q, String notice) {
        String query = q.get("q") == null ? "" : q.get("q");
        int grp = 0;
        try {
            grp = Integer.parseInt(q.get("grp") == null ? "0" : q.get("grp"));
        } catch (Exception ignored) {
        }
        String msg = notice != null ? notice : q.get("msg");

        StringBuilder b = new StringBuilder();
        b.append("<!doctype html><html lang=ru><head><meta charset=utf-8>");
        b.append("<meta name=viewport content='width=device-width,initial-scale=1'><title>Карты</title><style>");
        b.append("*{box-sizing:border-box}html{-webkit-text-size-adjust:100%;text-size-adjust:100%}");
        b.append("body{background:#101010;color:#e8e8e8;font:15px/1.45 -apple-system,Roboto,sans-serif;margin:0 auto;padding:16px;max-width:820px;overflow-wrap:anywhere}");
        b.append("h1{font-size:18px;margin:0 0 10px}h2{font-size:15px;margin:20px 0 8px;color:#9fd}");
        b.append(".card{background:#1b1b1b;border:1px solid #2a2a2a;border-radius:10px;padding:12px;margin:10px 0}");
        b.append(".muted{color:#888;font-size:13px}.ok{color:#7ec97e}.warn{color:#e0b050}");
        b.append("button{background:#2f7d4f;color:#fff;border:0;border-radius:8px;padding:9px 14px;font:inherit}");
        b.append("button.gray{background:#333}button.red{background:#7d2f2f}");
        b.append("input[type=text],textarea{width:100%;background:#0b0b0b;color:#e8e8e8;border:1px solid #2a2a2a;border-radius:8px;padding:9px;font:inherit}");
        b.append("textarea{min-height:70px;font-size:13px}.row{display:flex;flex-wrap:wrap;gap:6px;align-items:center}");
        b.append("code{background:#0b0b0b;padding:1px 4px;border-radius:4px;font-size:13px;word-break:break-all}");
        b.append("</style></head><body>");
        b.append("<h1>Карты: поиск и правка</h1>");
        b.append("<div class=card><form method=get action=/cards><input type=text name=q value='").append(esc(query))
                .append("' placeholder='Bolt или Молния'><div class=row style='margin-top:8px'>")
                .append("<button>Искать</button><a href='/' style='color:#7ec97e;margin-left:8px'>на главную</a></div></form></div>");

        if (msg != null && !msg.isEmpty()) {
            b.append("<div class='card ok'>").append(esc(msg)).append("</div>");
        }

        if (grp > 0) {
            List<Cards.Entry> texts = cards.texts(grp);
            b.append("<h2>Тексты карты #").append(grp).append("</h2>");
            if (texts.isEmpty()) {
                b.append("<div class='card muted'>У этой карты нет текстовых правил в базе (только название).</div>");
            }
            for (int i = 0; i < texts.size(); i++) {
                appendEditor(b, texts.get(i), query, grp);
            }
        }

        if (query.trim().length() >= 2) {
            List<Cards.Entry> found = cards.search(query, 25);
            b.append("<h2>Найдено: ").append(found.size()).append("</h2>");
            if (found.isEmpty()) {
                b.append("<div class='card muted'>Ничего не найдено. Убедитесь, что модуль скопировал базы игры.</div>");
            }
            for (int i = 0; i < found.size(); i++) {
                Cards.Entry e = found.get(i);
                appendEditor(b, e, query, grp);
                if (e.grpId > 0) {
                    b.append("<div style='margin:-6px 0 14px 4px'><a style='color:#7ec97e;font-size:13px' href='/cards?q=")
                            .append(urlEncode(query)).append("&grp=").append(e.grpId)
                            .append("'>показать текст правил этой карты</a></div>");
                }
            }
        } else if (grp == 0) {
            b.append("<div class='card muted'>Введите хотя бы два символа. Искать можно и по-русски, и по-английски.</div>");
        }

        b.append("</body></html>");
        return b.toString();
    }

    private void appendEditor(StringBuilder b, Cards.Entry e, String query, int grp) {
        boolean has = e.ru != null && !e.ru.trim().isEmpty();
        b.append("<div class=card>");
        b.append("<div class=muted>").append("text".equals(e.kind) ? "правила карты" : ("ui".equals(e.kind) ? "интерфейс" : "название карты"));
        if (e.title != null && !e.title.equals(e.en)) b.append(" · ").append(esc(e.title));
        b.append(has ? " · <span class=ok>переведено</span>" : " · <span class=warn>не переведено</span>");
        b.append("</div><div style='font-size:14px;margin:6px 0'>").append(esc(e.en)).append("</div>");
        b.append("<form method=post action=/pair_save>");
        b.append("<input type=hidden name=en value='").append(esc(e.en)).append("'>");
        b.append("<input type=hidden name=kind value='").append(esc(e.kind)).append("'>");
        b.append("<input type=hidden name=q value='").append(esc(query)).append("'>");
        b.append("<input type=hidden name=grp value='").append(grp).append("'>");
        b.append("<textarea name=ru>").append(esc(e.ru == null ? "" : e.ru)).append("</textarea>");
        b.append("<div class=row style='margin-top:8px'><button>Сохранить</button></div></form>");
        if (has) {
            b.append("<form method=post action=/pair_del style='margin-top:6px'>");
            b.append("<input type=hidden name=en value='").append(esc(e.en)).append("'>");
            b.append("<input type=hidden name=q value='").append(esc(query)).append("'>");
            b.append("<input type=hidden name=grp value='").append(grp).append("'>");
            b.append("<button class=red>Сбросить на английский</button></form>");
        }
        b.append("</div>");
    }

    private void saveLlmFromForm(Map<String, String> f) {
        float temp = llm.temperature();
        try {
            if (f.get("temp") != null && !f.get("temp").trim().isEmpty()) {
                temp = Float.parseFloat(f.get("temp").trim());
            }
        } catch (Exception ignored) {
        }
        String chosen = f.get("model");
        if (f.get("model_custom") != null && !f.get("model_custom").trim().isEmpty()) {
            chosen = f.get("model_custom").trim();
        }
        String key = f.get("key");
        if (key == null || key.trim().isEmpty()) key = llm.key();   // пустое поле — ключ не меняем
        llm.save(f.get("base"), key, chosen, f.get("prompt"), temp);
    }

    private boolean authorized(Map<String, String> headers, Map<String, String> query) {
        if (token.equals(query.get("t"))) return true;
        String cookie = headers.get("cookie");
        if (cookie == null) return false;
        String[] parts = cookie.split(";");
        for (int i = 0; i < parts.length; i++) {
            String c = parts[i].trim();
            if (c.equals(COOKIE + "=" + token)) return true;
        }
        return false;
    }

    private static boolean isLocalOrigin(Map<String, String> headers) {
        String origin = headers.get("origin");
        if (origin != null && !origin.isEmpty()) {
            return origin.startsWith("http://127.0.0.1:") || origin.startsWith("http://localhost:")
                    || origin.equals("http://127.0.0.1") || origin.equals("http://localhost");
        }
        String ref = headers.get("referer");
        if (ref != null && !ref.isEmpty()) {
            return ref.startsWith("http://127.0.0.1:") || ref.startsWith("http://localhost:")
                    || ref.startsWith("http://127.0.0.1/") || ref.startsWith("http://localhost/");
        }
        return true;
    }

    private static String dateStr(long ms) {
        return new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(new Date(ms));
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /* ------------------------------------------------------------------ HTTP низкоуровнево */

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            buf.write(b);
            if (b == '\r') {
                state = (state == 2) ? 3 : 1;
            } else if (b == '\n') {
                state = (state == 1) ? 2 : (state == 3 ? 4 : 0);
            } else {
                state = 0;
            }
            if (state == 4) break;
            if (buf.size() > 65536) return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readBody(InputStream in, int len) throws IOException {
        byte[] out = new byte[Math.max(len, 0)];
        int off = 0;
        while (off < out.length) {
            int n = in.read(out, off, out.length - off);
            if (n < 0) break;
            off += n;
        }
        return out;
    }

    private static void send(Socket s, int code, String type, byte[] body) throws IOException {
        OutputStream out = s.getOutputStream();
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void sendAttachment(Socket s, String filename, String type, byte[] body) throws IOException {
        OutputStream out = s.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + filename + "\"\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void redirect(Socket s) throws IOException {
        redirectTo(s, "/");
    }

    private static void redirectTo(Socket s, String location) throws IOException {
        OutputStream out = s.getOutputStream();
        String head = "HTTP/1.1 303 See Other\r\nLocation: " + location
                + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /* ------------------------------------------------------------------ разбор форм */

    private static final class Part {
        String name;
        String filename;
        byte[] data;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) return out;
        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            int eq = pairs[i].indexOf('=');
            if (eq <= 0) continue;
            out.put(urlDecode(pairs[i].substring(0, eq)), urlDecode(pairs[i].substring(eq + 1)));
        }
        return out;
    }

    private static Map<String, String> form(byte[] body) {
        Map<String, String> out = new LinkedHashMap<>();
        String s = new String(body, StandardCharsets.UTF_8);
        String[] pairs = s.split("&");
        for (int i = 0; i < pairs.length; i++) {
            int eq = pairs[i].indexOf('=');
            if (eq <= 0) continue;
            out.put(urlDecode(pairs[i].substring(0, eq)), urlDecode(pairs[i].substring(eq + 1)));
        }
        return out;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static List<Part> multipart(String contentType, byte[] body) {
        List<Part> out = new ArrayList<>();
        String boundary = null;
        String[] bits = contentType.split(";");
        for (int i = 0; i < bits.length; i++) {
            String t = bits[i].trim();
            if (t.toLowerCase(Locale.US).startsWith("boundary=")) {
                boundary = t.substring("boundary=".length()).replace("\"", "");
            }
        }
        if (boundary == null) return out;

        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] crlfcrlf = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

        int pos = indexOf(body, delim, 0);
        while (pos >= 0) {
            int start = pos + delim.length;
            if (start + 1 < body.length && body[start] == '-' && body[start + 1] == '-') break;
            if (start + 1 < body.length && body[start] == '\r' && body[start + 1] == '\n') start += 2;

            int next = indexOf(body, delim, start);
            if (next < 0) break;

            int end = next;
            if (end >= 2 && body[end - 2] == '\r' && body[end - 1] == '\n') end -= 2;

            int hdrEnd = indexOf(body, crlfcrlf, start);
            if (hdrEnd < 0 || hdrEnd > end) {
                pos = next;
                continue;
            }

            String hdrs = new String(body, start, hdrEnd - start, StandardCharsets.UTF_8);
            Part p = new Part();
            String[] hl = hdrs.split("\r\n");
            for (int i = 0; i < hl.length; i++) {
                if (hl[i].toLowerCase(Locale.US).startsWith("content-disposition:")) {
                    p.name = attr(hl[i], "name");
                    p.filename = attr(hl[i], "filename");
                }
            }
            int dataStart = hdrEnd + 4;
            int size = end - dataStart;
            if (size >= 0 && (p.name != null || p.filename != null)) {
                p.data = new byte[size];
                System.arraycopy(body, dataStart, p.data, 0, size);
                out.add(p);
            }
            pos = next;
        }
        return out;
    }

    private static String attr(String header, String key) {
        String low = header.toLowerCase(Locale.US);
        String needle = key.toLowerCase(Locale.US) + "=";
        int from = 0;
        int i = -1;
        while ((from = low.indexOf(needle, from)) >= 0) {
            if (from == 0 || low.charAt(from - 1) == ';' || Character.isWhitespace(low.charAt(from - 1))) {
                i = from;
                break;
            }
            from += needle.length();
        }
        if (i < 0) return null;
        int q = i + needle.length();
        if (q >= header.length()) return null;
        char c = header.charAt(q);
        if (c == '"') {
            int end = header.indexOf('"', q + 1);
            if (end < 0) return null;
            return header.substring(q + 1, end);
        }
        int end = header.indexOf(';', q);
        if (end < 0) end = header.length();
        return header.substring(q, end).trim();
    }

    private static byte[] readAll(File f) throws IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(from, 0); i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
    private volatile boolean autoMasterTried;

    private synchronized void startDefaultPacks() {
        if (autoMasterTried) return;
        autoMasterTried = runJob("загрузка двух словарей", () -> {
            StringBuilder result = new StringBuilder();
            String[] names = {"dict-master.zip", "dict-claude.zip"};
            String[] urls = {PackStore.DEFAULT_SYNC_URL, PackStore.CLAUDE_SYNC_URL};
            for (int i = 0; i < names.length; i++) {
                if (store.hasDefaultPack(names[i])) continue;
                try {
                    syncNotice = "скачиваю: " + names[i];
                    PackStore.Info info = store.download(urls[i], false, false);
                    if (store.active() == null) store.setActive(info.slug);
                    cachedStatus = null;
                    result.append(info.name).append(" — ").append(info.pairs).append(" пар\n");
                } catch (Exception e) {
                    result.append(names[i]).append(": ").append(e.getMessage()).append("\n");
                }
            }
            syncNotice = result.toString();
        });
    }

    /** Скачивание перевода по ссылке (пусто — мастер-словарь) в фоне, с итогом в syncNotice. */
    private void startPull(final String url, final boolean merge) {
        runJob("скачивание перевода", new Runnable() {
            @Override
            public void run() {
                try {
                    syncNotice = "скачиваю: " + (url == null || url.trim().isEmpty() ? PackStore.DEFAULT_SYNC_URL : url.trim());
                    PackStore.Info info = store.download(url, merge);
                    store.setActive(info.slug);
                    cachedStatus = null;
                    String err = injector.rebuildIfStale(store);
                    syncNotice = (merge ? "дополнено: " : "загружено: ") + info.name + " — всего " + info.pairs + " пар"
                            + (info.rejected > 0 ? ", отклонено валидатором " + info.rejected + "\n" + info.report : "")
                            + (err != null ? "\nсловарь для игры: " + err : "");
                } catch (Throwable e) {
                    syncNotice = "не удалось скачать перевод: " + e.getMessage();
                }
            }
        });
    }

}
