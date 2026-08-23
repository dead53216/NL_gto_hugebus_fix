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
 * 診斷輸出。<b>全部集中在 {@code logs/hugebusfix.log} 一個檔</b>，不設印量上限——
 * 檔案獨立且有 32 MB 輪替，不需要再靠上限省空間。
 *
 * <p>{@code latest.log} 只留一行指路（在 {@link #init}），其餘一概不寫。
 * 1.2.x 曾把「重要的行」同時寫兩邊，結果是同一件事要維護兩套判斷、
 * 而且看 {@code latest.log} 的人拿到的永遠是殘缺版本。一個檔案就沒有這個問題。
 *
 * <p>唯一的例外是<b>寫檔失敗</b>：那時退回 log4j，否則診斷會整個消失。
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
        line("[hugebusfix] === NL_gto_hugebus_fix v{} 診斷日誌｜{} ===", version,
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        // latest.log 唯一會出現的一行：告訴看它的人真正的診斷在哪。
        LOG.error("[hugebusfix] v{} 診斷全部寫在 {}（latest.log 不再重複）。", version, file);
    }

    /**
     * 寫一行診斷。全部集中在獨立檔；只有在寫檔壞掉時才退回 {@code latest.log}，
     * 免得診斷整個消失。
     */
    static void line(String fmt, Object... args) {
        String msg = format(fmt, args);
        if (!write(msg)) LOG.error(msg);
    }

    /** @return 是否確實寫進獨立檔；false 代表呼叫端要自己退回 log4j。 */
    private static boolean write(String msg) {
        synchronized (LOCK) {
            if (broken || out == null) return false;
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
                return true;
            } catch (Throwable t) {
                broken = true;
                LOG.error("[hugebusfix] 獨立日誌寫入失敗（{}）——之後全部改寫 latest.log。", t.toString());
                return false;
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
