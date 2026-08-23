package com.gtohugebusfix;

import net.minecraftforge.fml.loading.FMLPaths;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 診斷輸出。分兩條路：
 *
 * <ul>
 *   <li><b>{@code logs/hugebusfix.log}（本檔案自己寫）</b>——全部訊息，不設上限。
 *       獨立出來才敢把每一筆插入都記下來：1.1.0 把導回記錄壓在前 5 筆，
 *       就是怕洗爆整合包共用的 {@code latest.log}，結果第 6 筆之後出的事一律查不到。</li>
 *   <li><b>{@code latest.log}（走 log4j，ERROR 級別）</b>——只有載入、自檢、警告這些
 *       「一定要讓人看到」的行。使用者回報時通常只會貼 {@code latest.log}，
 *       關鍵結論必須留在那裡。</li>
 * </ul>
 *
 * <p>刻意<b>不</b>用 log4j 的程式化 appender：那要碰 log4j-core 的內部 API，
 * 在 Forge 的 module 環境下是額外的失敗點，而這個檔案唯一的職責就是「一定要寫得出來」。
 * 自己開一個 {@link BufferedWriter} 沒有這個風險。
 */
final class HugeBusLog {

    private static final Logger LOG = LogManager.getLogger("gtohugebusfix");

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    /** 超過就換檔，只留一份 {@code .old}。單場遊戲逐筆記錄很容易長，但不能無限長。 */
    private static final long MAX_BYTES = 32L * 1024 * 1024;

    private static final Object LOCK = new Object();

    private static Path file;
    private static BufferedWriter out;
    private static long written;
    /** 開檔失敗過就不再重試，避免每筆插入都戳一次檔案系統。 */
    private static boolean broken;

    private HugeBusLog() {}

    /** 在 mod 構造子呼叫。開檔失敗不影響 mod 運作，只是退回只寫 latest.log。 */
    static void init(String version) {
        synchronized (LOCK) {
            try {
                Path dir = FMLPaths.GAMEDIR.get().resolve("logs");
                Files.createDirectories(dir);
                file = dir.resolve("hugebusfix.log");
                roll();
                open();
            } catch (Throwable t) {
                broken = true;
                LOG.error("[hugebusfix] 開不了獨立日誌檔（{}）——診斷訊息只會出現在 latest.log。", t.toString());
                return;
            }
        }
        both("[hugebusfix] === NL_gto_hugebus_fix v{} 診斷日誌｜{} ===", version,
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        LOG.error("[hugebusfix] 逐筆診斷寫在 {}（latest.log 只留載入、自檢與警告）。", file);
    }

    /** 兩邊都寫：{@code latest.log} 看得到，獨立檔也有。給載入、自檢、警告用。 */
    static void both(String fmt, Object... args) {
        String msg = format(fmt, args);
        LOG.error(msg);
        write(msg);
    }

    /** 只寫獨立檔。給逐筆插入這種高頻記錄用。 */
    static void detail(String fmt, Object... args) {
        if (broken) return;
        write(format(fmt, args));
    }

    private static void write(String msg) {
        synchronized (LOCK) {
            if (broken || out == null) return;
            try {
                String line = "[" + LocalDateTime.now().format(STAMP) + "] " + msg + System.lineSeparator();
                out.write(line);
                // 逐行 flush：遊戲當掉／使用者直接關視窗時，沒 flush 的內容就沒了，
                // 而診斷日誌最需要的往往正是最後那幾行。
                out.flush();
                written += line.length();
                if (written >= MAX_BYTES) {
                    out.close();
                    roll();
                    open();
                }
            } catch (Throwable t) {
                broken = true;
                LOG.error("[hugebusfix] 獨立日誌寫入失敗（{}）——之後只寫 latest.log。", t.toString());
            }
        }
    }

    private static void roll() throws IOException {
        if (Files.exists(file)) {
            Files.move(file, file.resolveSibling("hugebusfix.log.old"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void open() throws IOException {
        out = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        written = 0L;
    }

    /** log4j 的 {@code {}} 佔位符自己實作一份，讓兩條路吃同一組參數。 */
    private static String format(String fmt, Object... args) {
        if (args == null || args.length == 0) return fmt;
        StringBuilder sb = new StringBuilder(fmt.length() + 32);
        int arg = 0;
        for (int i = 0; i < fmt.length(); i++) {
            char c = fmt.charAt(i);
            if (c == '{' && i + 1 < fmt.length() && fmt.charAt(i + 1) == '}' && arg < args.length) {
                sb.append(args[arg++]);
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
