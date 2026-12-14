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
    private String cachedStatus = null;
    private volatile String exportNotice = null;
    private long cachedStatusAt = 0;

    public RuServer(Context context) {
        this.ctx = context.getApplicationContext();
        this.store = new PackStore(this.ctx);
        this.injector = new Injector(this.ctx);
        this.module = new Module(this.ctx);
        this.export = new Export(this.ctx);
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

            long len = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    len = Long.parseLong(cl);
                } catch (NumberFormatException ignored) {
                }
            }
            byte[] body = readBody(in, (int) Math.min(len, (long) MAX_BODY));

            if ("GET".equals(method) && "/".equals(route)) {
                send(s, 200, "text/html; charset=utf-8",
                        page(null, query.contains("launched=1")).getBytes(StandardCharsets.UTF_8));
            } else if ("GET".equals(method) && "/log".equals(route)) {
                send(s, 200, "text/plain; charset=utf-8", injector.readLog().getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/upload".equals(route)) {
                upload(s, headers, body);
            } else if ("POST".equals(method) && "/select".equals(route)) {
                store.setActive(form(body).get("name"));
                autoPatch.refreshIfEnabled(store);
                redirect(s);
            } else if ("POST".equals(method) && "/module".equals(route)) {
                String msg;
                try {
                    File z = module.buildZip();
                    msg = "модуль собран: " + z.getAbsolutePath();
                } catch (Exception e) {
                    msg = "ошибка сборки модуля: " + e.getMessage();
                }
                exportNotice = msg;
                redirectTo(s, "/?exported=1");
            } else if ("GET".equals(method) && "/module.zip".equals(route)) {
                File z = new File(module.ext(), Module.ZIP);
                if (z.exists()) send(s, 200, "application/zip", readAll(z));
                else send(s, 404, "text/plain; charset=utf-8", "нет файла".getBytes(StandardCharsets.UTF_8));
            } else if ("POST".equals(method) && "/export".equals(route)) {
                String msg;
                try {
                    msg = "собрано: " + export.build(store);
                } catch (Exception e) {
                    msg = "ошибка экспорта: " + e.getMessage();
                }
                exportNotice = msg;
                redirectTo(s, "/?exported=1");
            } else if ("GET".equals(method) && "/export.zip".equals(route)) {
                File zf = export.zipFile();
                if (zf.exists()) {
                    send(s, 200, "application/zip", readAll(zf));
                } else {
                    send(s, 404, "text/plain; charset=utf-8", "нет архива".getBytes(StandardCharsets.UTF_8));
                }
            } else if ("POST".equals(method) && "/delete".equals(route)) {
                store.delete(form(body).get("name"));
                redirect(s);
            } else if ("POST".equals(method) && "/launch".equals(route)) {
                injector.launchWithActive(store);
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
        for (int i = 0; i < parts.size(); i++) {
            Part p = parts.get(i);
            if (p.data == null || p.data.length == 0) continue;
            try {
                PackStore.Info info = store.save(p.filename, p.data);
                store.setActive(info.slug);
                cachedStatus = null;
                message = "загружено: " + info.name + " (" + info.pairs + " пар)";
            } catch (Exception e) {
                message = "ошибка разбора: " + e.getMessage();
            }
            break;
        }
        send(s, 200, "text/html; charset=utf-8",
                page(message, false).getBytes(StandardCharsets.UTF_8));
    }

    /* --------------------------------------------------------------- HTML-страница */

    private String page(String notice, boolean launched) {
        String active = store.active();
        StringBuilder b = new StringBuilder();
        b.append("<!doctype html><html lang=ru><head><meta charset=utf-8>");
        b.append("<meta name=viewport content='width=device-width,initial-scale=1'>");
        if (launched) b.append("<meta http-equiv=refresh content=4>");
        b.append("<title>MTGA RU</title><style>");
        b.append("body{background:#101010;color:#e8e8e8;font:15px/1.45 -apple-system,Roboto,sans-serif;margin:0;padding:18px}");
        b.append("h1{font-size:19px;margin:0 0 4px}h2{font-size:15px;margin:24px 0 8px;color:#9fd}");
        b.append(".muted{color:#888;font-size:13px}.card{background:#1b1b1b;border:1px solid #2a2a2a;border-radius:10px;padding:12px;margin:10px 0}");
        b.append("button,input[type=file]{font:inherit}");
        b.append("button{background:#2f7d4f;color:#fff;border:0;border-radius:8px;padding:9px 14px;margin:4px 4px 0 0}");
        b.append("button.big{display:block;width:100%;padding:18px;font-size:17px;font-weight:600;border-radius:12px;margin:6px 0 0}");
        b.append("button.gray{background:#333}button.red{background:#7d2f2f}");
        b.append("pre{background:#0b0b0b;border:1px solid #2a2a2a;border-radius:8px;padding:10px;white-space:pre-wrap;font-size:12px;max-height:320px;overflow:auto}");
        b.append("table{width:100%;border-collapse:collapse}td{padding:6px 4px;border-bottom:1px solid #242424;vertical-align:top}");
        b.append(".ok{color:#7ec97e}.warn{color:#e0b050}");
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
            b.append("<form method=post action=/launch><button class=big>Запустить игру с переводом</button></form>");
            b.append("<div class=muted style='margin-top:8px'>Если MTG Arena уже запущена с этим же переводом — лаунчер просто откроет её, ничего не убивая. Если без перевода или перевод обновился — остановит и запустит заново. В фоне он ничего не держит: закрыли приложение — процесс завершён.</div>");
        }
        b.append("</div>");

        /* --- модуль KernelSU --- */
        String ms = moduleStatus();
        b.append("<h2>Модуль KernelSU</h2><div class=card>");
        boolean ok = !"не установлен".equals(ms);
        b.append(ok ? "<b class=ok>Модуль установлен:</b> " + esc(ms)
                    : "<b>Модуль не установлен.</b> Без него перевод не подключится: root есть только у модуля, приложение ничего не запрашивает.");
        b.append("<div class=muted style='margin:8px 0'>Установка один раз: KernelSU Manager → Модули → Установить из файла → ");
        b.append("выбрать <code>").append(esc(module.ext().getAbsolutePath() + "/" + Module.ZIP)).append("</code>, затем перезагрузка.</div>");
        b.append("<form method=post action=/module style='display:inline'><button>Собрать файл модуля</button></form> ");
        if (ok) b.append("<a href='/module.zip' style='color:#7ec97e'>скачать zip</a>");
        b.append("</div>");

        if (launched) {
            b.append("<div class='card ok'>Игра запущена. Агент подключается к процессу — лог ниже обновляется автоматически.</div>");
        }
        if (notice != null) {
            b.append("<div class='card ok'>").append(esc(notice)).append("</div>");
        }

        /* --- загрузка перевода --- */
        b.append("<h2>Загрузить перевод</h2>");
        b.append("<form method=post action=/upload enctype=multipart/form-data>");
        b.append("<div class=card><input type=file name=pack accept='.zip,.txt,text/plain'>");
        b.append("<div class=muted style='margin:8px 0'>zip с <code>Text/*.txt</code> или один <code>.txt</code> в формате «английский=русский»</div>");
        b.append("<button>Загрузить</button></div></form>");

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
                b.append("<div class=muted>").append(p.pairs).append(" пар · ")
                        .append(p.kbytes()).append(" КБ · ").append(dateStr(p.time)).append("</div></td><td style='text-align:right;white-space:nowrap'>");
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
                    .append(" · ").append(zf.length() / 1024).append(" КБ · <a style='color:#7ec97e' href='/export.zip'>скачать</a></div>");
        }
        if (exportNotice != null) {
            b.append("<div class=ok>").append(esc(exportNotice)).append("</div>");
        }
        b.append("</div>");

        /* --- лог --- */
        b.append("<h2>Лог агента</h2><pre>").append(esc(injector.readLog())).append("</pre>");
        b.append("<div class=muted>Требуется root (KernelSU): инъекция в чужой процесс иначе невозможна. ")
                .append("Разрешение выдаётся один раз и дальше не спрашивается.</div>");
        b.append("</body></html>");
        return b.toString();
    }

    private static String dateStr(long ms) {
        return new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.US).format(new Date(ms));
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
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
            if (t.startsWith("boundary=")) {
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
        String needle = key + "=";
        int i = header.indexOf(needle);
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
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toByteArray();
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
}
