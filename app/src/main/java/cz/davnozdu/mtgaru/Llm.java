package cz.davnozdu.mtgaru;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Настройки и вызовы LLM: DeepSeek, Ollama Cloud или любой OpenAI-совместимый сервер.
 * Ключ хранится в приватных SharedPreferences приложения и на диск в открытом виде не пишется.
 */
public class Llm {

    public static final String DEEPSEEK = "https://api.deepseek.com/v1";
    public static final String OLLAMA = "https://ollama.com/v1";

    public static final String DEFAULT_PROMPT =
            "Ты переводишь игровой клиент MTG Arena (Magic: The Gathering) на русский язык.\n"
          + "Каждая строка — фрагмент интерфейса этой игры, а не свободный текст. Тип строки указан в поле kind:\n"
          + "  [интерфейс] — кнопки, меню, подсказки: коротко, как в официальном русском клиенте;\n"
          + "  [название карты] — имя карты, официальное русское название из карточки MTG;\n"
          + "  [правила карты] — текст в рамке карты на столе; он обязан уместиться в эту рамку.\n"
          + "\n"
          + "РАМКА КАРТЫ — ГЛАВНОЕ ОГРАНИЧЕНИЕ. В MTG Arena это 3 строки по 38 символов; что длиннее — обрезается\n"
          + "или уезжает за край. У каждой строки есть max — жёсткий предел видимых символов (теги <…> не считаются,\n"
          + "символ маны {…} считается за 2) и max_lines — предел строк при переносе по 38 символов.\n"
          + "Перед ответом посчитай длину каждого перевода. Если она больше max — перепиши короче, пока не влезет.\n"
          + "Русский длиннее английского, поэтому сразу пиши в сжатом стиле правил MTG:\n"
          + "  «Whenever …» → «Когда …» (не «Каждый раз, когда»);\n"
          + "  «creatures you control» → «ваши существа», «another creature you control» → «другое ваше существо»;\n"
          + "  «enters» → «выходит» (без «на поле битвы»), «leaves the battlefield» → «покидает поле»;\n"
          + "  «until end of turn» → «до конца хода», «at the beginning of your upkeep» → «в начале вашего обслуживания»;\n"
          + "  «mill N» → «перемелите N», «draw a card» → «возьмите карту», «deals N damage to» → «наносит N урона»;\n"
          + "  «put a +1/+1 counter on» → «положите жетон +1/+1 на», «create a … token» → «создайте фишку …»;\n"
          + "  «noncreature spell» → «заклинание не существа», «each opponent» → «каждый оппонент».\n"
          + "Убирай вводные слова и повторы, не добавляй пояснений, которых нет в оригинале. Смысл и все условия\n"
          + "сохраняй полностью — сокращай формулировку, а не правило.\n"
          + "\n"
          + "Обязательно:\n"
          + "1. Плейсхолдеры и разметка — дословно: {mana}, {card}, {player}, %s, %1$s, {T}, {C}, +1/+1,\n"
          + "   теги <#RRGGBB>, </color>, <b>, <i>, <nobr>, <size=..>, <sprite …>. Число { } < > в переводе = в оригинале.\n"
          + "2. Символы маны не переводить: {W}, {U}, {B}, {R}, {G}, {X}, {2}, {W/P}, {oH}. Символ ~ оставлять как есть.\n"
          + "3. Термины механик — как в официальном русском MTG: Flying — Полёт, Trample — Пробивной удар,\n"
          + "   Haste — Ускорение, First strike — Первый удар, Deathtouch — Смертельное касание, Lifelink — Цепь жизни,\n"
          + "   Menace — Угроза, Vigilance — Бдительность, Reach — Досягаемость, Flash — Миг, Scry — Предсказание,\n"
          + "   Ward — Оберег, Hexproof — Порчеустойчивость, Indestructible — Неразрушимость.\n"
          + "4. Имена карт — официальные русские названия; если не знаешь — транслитерация, принятая у нас.\n"
          + "5. CARDNAME — служебный плейсхолдер имени карты, оставлять дословно, не заменять на ~ и не убирать.\n"
          + "   Переводы строк (\\n) — ровно там же и столько же, сколько в оригинале; в однострочный текст не добавлять.\n"
          + "6. Ответ — только JSON-объект {\"<id>\":\"<перевод>\"} с теми же id. Без markdown и комментариев.";

    /** Прежний промт по умолчанию (до версии 1.25): у кого он сохранён без правок — обновляем. */
    private static final String LEGACY_PROMPT =
            "Ты переводишь игровой клиент MTG Arena (Magic: The Gathering) на русский язык.\n"
          + "Каждая строка — фрагмент интерфейса этой игры, а не свободный текст. Тип строки указан в префиксе:\n"
          + "  [интерфейс] — кнопки, меню, подсказки: коротко, как в официальном русском клиенте;\n"
          + "  [название карты] — имя карты, официальное русское название из карточки MTG;\n"
          + "  [правила карты] — текст в рамке карты на столе; он обязан уместиться в эту рамку.\n"
          + "\n"
          + "Рамка карты в MTG Arena: при обычном шрифте 3 строки по 38 символов, дальше текст обрезается\n"
          + "или уезжает за край. Поэтому для [правила карты] действует жёсткое правило: перевод не длиннее\n"
          + "указанного бюджета max и не длиннее оригинала более чем на 10%. Сокращай формулировку, но не смысл:\n"
          + "убирай вводные слова, используй принятые в MTG короткие обороты («возьмите карту», «изгоняет»,\n"
          + "«поверните», «пожертвуйте»), не повторяй имя карты там, где в оригинале стоит ~.\n"
          + "\n"
          + "Обязательно:\n"
          + "1. Плейсхолдеры и разметка — дословно: {mana}, {card}, {player}, %s, %1$s, {T}, {C}, +1/+1,\n"
          + "   теги <#RRGGBB>, </color>, <b>, <i>, <nobr>, <size=..>.\n"
          + "2. Символы маны не переводить: {W}, {U}, {B}, {R}, {G}, {X}, {2}, {W/P}. Символ ~ оставлять как есть.\n"
          + "3. Термины механик — как в официальном русском MTG: Flying — Полёт, Trample — Пробивной удар,\n"
          + "   Haste — Ускорение, First strike — Первый удар, Deathtouch — Смертельное касание, Lifelink — Цепь жизни,\n"
          + "   Menace — Угроза, Vigilance — Бдительность, Reach — Досягаемость, Flash — Миг, Scry — Предсказание,\n"
          + "   Ward — Оберег, Hexproof — Порчеустойчивость, Indestructible — Неразрушимость.\n"
          + "4. Имена карт — официальные русские названия; если не знаешь — транслитерация, принятая у нас.\n"
          + "5. CARDNAME — служебный плейсхолдер имени карты, оставлять дословно, не заменять на ~ и не убирать.\n"
          + "   Переводы строк внутри значения запрещены, только одна строка.\n"
          + "6. Ответ — только JSON-объект {\"<id>\":\"<перевод>\"} с теми же id. Без markdown и комментариев.";

    private final SharedPreferences p;

    public Llm(Context ctx) {
        p = ctx.getApplicationContext().getSharedPreferences("llm", Context.MODE_PRIVATE);
    }

    public String base() {
        return trimSlash(p.getString("base", DEEPSEEK));
    }

    private static String trimSlash(String s) {
        if (s == null) return "";
        String t = s.trim();
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    public String key() {
        return p.getString("key", "");
    }

    public String model() {
        return p.getString("model", "deepseek-chat");
    }

    /** Строка, добавленная в промт позже: по ней узнаём старый сохранённый промт. */
    private static final String CARDNAME_RULE =
            "5. CARDNAME — служебный плейсхолдер имени карты, оставлять дословно, не заменять на ~ и не убирать.\n"
          + "   ";

    public String prompt() {
        String saved = p.getString("prompt", DEFAULT_PROMPT);
        if (saved.equals(DEFAULT_PROMPT)) return saved;
        // старый промт по умолчанию (в т.ч. ещё без правила про CARDNAME) — пользователь его не правил
        if (saved.equals(LEGACY_PROMPT) || saved.equals(LEGACY_PROMPT.replace(CARDNAME_RULE, "5. "))) {
            p.edit().putString("prompt", DEFAULT_PROMPT).apply();
            return DEFAULT_PROMPT;
        }
        return saved;
    }

    public boolean noReasoning() {
        return p.getBoolean("no_reasoning", true);
    }

    public float temperature() {
        return p.getFloat("temp", 0.2f);
    }

    public void save(String base, String key, String model, String prompt, float temp) {
        String cleanBase = trimSlash(base);
        p.edit()
                .putString("base", cleanBase.isEmpty() ? DEEPSEEK : cleanBase)
                .putString("key", key == null ? "" : key.trim())
                .putString("model", model == null || model.trim().isEmpty() ? "deepseek-chat" : model.trim())
                .putString("prompt", prompt == null || prompt.trim().isEmpty() ? DEFAULT_PROMPT : prompt)
                .putFloat("temp", temp)
                .apply();
    }

    /** Список моделей переживает перезапуск приложения. */
    public void saveModels(List<String> models) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < models.size(); i++) {
            if (i > 0) b.append('\n');
            b.append(models.get(i));
        }
        p.edit().putString("models", b.toString()).apply();
    }

    public List<String> savedModels() {
        String s = p.getString("models", "");
        List<String> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        String[] lines = s.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) out.add(lines[i].trim());
        }
        return out;
    }

    public boolean configured() {
        return !key().isEmpty() && !base().isEmpty() && !model().isEmpty();
    }

    /** Список моделей: GET {base}/models. */
    public List<String> models() throws IOException {
        HttpURLConnection c = open(base() + "/models", "GET");
        int code;
        String body;
        try {
            code = c.getResponseCode();
            body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        } finally {
            c.disconnect();
        }
        if (code >= 400) throw new IOException("HTTP " + code + ": " + shortText(body));
        List<String> out = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(body);
            JSONArray arr = o.optJSONArray("data");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.optJSONObject(i) == null ? null : arr.optJSONObject(i).optString("id", "");
                    if (id != null && !id.isEmpty()) out.add(id);
                }
            }
        } catch (Exception e) {
            throw new IOException("не разобрал ответ: " + shortText(body));
        }
        java.util.Collections.sort(out);
        return out;
    }

    /** Один запрос к чату, возвращает содержимое ответа. */
    public String chat(String system, String user, int maxTokens) throws IOException {
        try {
            return chatOnce(system, user, maxTokens, noReasoning());
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (noReasoning() && m.startsWith("HTTP 400") && m.contains("reasoning")) {
                // сервер не знает параметр reasoning_effort — пробуем без него
                return chatOnce(system, user, maxTokens, false);
            }
            if (m.contains("ушла в размышления") && maxTokens < 32768) {
                // модель ушла в размышления — даём больше места и пробуем ещё раз
                return chatOnce(system, user, Math.min(32768, maxTokens * 2), noReasoning());
            }
            throw e;
        }
    }

    private String chatOnce(String system, String user, int maxTokens, boolean disableReasoning) throws IOException {
        JSONObject req = new JSONObject();
        try {
            req.put("model", model());
            req.put("temperature", temperature());
            if (disableReasoning) {
                // deepseek/mimo с рассуждением тратят весь max_tokens на размышления и возвращают пустоту
                req.put("reasoning_effort", "none");
            }
            req.put("max_tokens", maxTokens);
            req.put("stream", false);
            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "system").put("content", system));
            msgs.put(new JSONObject().put("role", "user").put("content", user));
            req.put("messages", msgs);
        } catch (Exception e) {
            throw new IOException("не собрал запрос: " + e.getMessage());
        }

        HttpURLConnection c = open(base() + "/chat/completions", "POST");
        int code;
        String body;
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] payload = req.toString().getBytes(StandardCharsets.UTF_8);
            // без длины HttpURLConnection шлёт тело чанками, и сервер на большом теле может зависнуть
            c.setFixedLengthStreamingMode(payload.length);
            android.util.Log.i("MTGARU", "POST " + base() + " bytes=" + payload.length + " model=" + model());
            long t0 = System.currentTimeMillis();
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            android.util.Log.i("MTGARU", "тело отправлено за " + (System.currentTimeMillis() - t0) + " мс");

            code = c.getResponseCode();
            android.util.Log.i("MTGARU", "ответ HTTP " + code + " через " + (System.currentTimeMillis() - t0) + " мс");
            body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            android.util.Log.i("MTGARU", "прочитано " + body.length() + " симв.");
        } finally {
            c.disconnect();
        }
        if (code >= 400) throw new IOException("HTTP " + code + ": " + shortText(body));
        try {
            JSONObject o = new JSONObject(body);
            JSONArray choices = o.optJSONArray("choices");
            if (choices == null || choices.length() == 0) throw new IOException("пустой ответ");
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg == null ? "" : msg.optString("content", "");
            if (content.isEmpty()) {
                String r = msg == null ? "" : msg.optString("reasoning_content", msg.optString("reasoning", ""));
                String fin = choices.getJSONObject(0).optString("finish_reason", "?");
                String prefix = r.length() > 0 ? "модель ушла в размышления, пустой content" : "пустой content";
                throw new IOException(prefix + " (finish=" + fin + ", reasoning=" + r.length()
                        + " симв.), хвост ответа: " + shortText(body));
            }
            return content;
        } catch (org.json.JSONException e) {
            throw new IOException("не разобрал ответ: " + shortText(body));
        }
    }

    private HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(90000);   // 90 с на ответ — иначе поток висит минутами
        c.setRequestProperty("Authorization", "Bearer " + key());
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "mtga-ru-launcher/1.0");
        return c;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) b.append(line).append('\n');
            return b.toString();
        }
    }

    private static String shortText(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }
}
