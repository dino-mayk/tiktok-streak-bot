package streakbot;

import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

public class StreakBot {

    static final String MESSAGE = "🔥";
    static final String TASK_NAME = "StreakBot";
    static final String SESSION_COOKIE = "sessionid";
    static final String MESSAGES_URL = "https://www.tiktok.com/messages";
    static final String LOGIN_URL = "https://www.tiktok.com/login";

    static final Path APP_DIR = Paths.get(System.getProperty("user.home"), ".tiktok-streak");
    static final Path PROFILE_DIR = APP_DIR.resolve("chrome-profile");
    static final Path STATE_FILE = APP_DIR.resolve("sent.txt");
    static final Path FRIENDS_FILE = APP_DIR.resolve("friends.txt");
    static final Path TASK_XML = APP_DIR.resolve("task.xml");
    static final Path LOG_FILE = APP_DIR.resolve("log.txt");
    static final Path LOGIN_FAIL_FILE = APP_DIR.resolve("login-failed.txt");

    static final boolean MINIMIZE_IN_BACKGROUND = true;
    static final int MAX_ATTEMPTS = 5;
    static final int RETRY_DELAY_SEC = 30;
    static final int LOGIN_TIMEOUT_MIN = 5;
    static final int CHAT_SEARCH_TIMEOUT_SEC = 5;

    static final List<String> LOGIN_PHRASES = List.of(
            "войти в tiktok", "войдите в tiktok", "log in to tiktok",
            "продолжить с google", "continue with google",
            "использовать телефон", "use phone / email / username");

    static final Set<String> RECIPIENTS = new LinkedHashSet<>();
    static final Set<String> SKIPPED = new LinkedHashSet<>();

    static boolean startMinimized = false;
    static int exitCode = 0;
    static java.util.logging.Logger seleniumLog;

    static class NotLoggedInException extends RuntimeException {
        NotLoggedInException(String message) {
            super(message);
        }
    }

    static class ChatNotFoundException extends RuntimeException {
        ChatNotFoundException(String message) {
            super(message);
        }
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(PROFILE_DIR);

        seleniumLog = java.util.logging.Logger.getLogger("org.openqa.selenium");
        seleniumLog.setLevel(java.util.logging.Level.SEVERE);

        if (args.length > 0 && args[0].equals("--run")) {
            redirectOutputToLog();
            startMinimized = MINIMIZE_IN_BACKGROUND;
            try {
                runDaily(true);
            } catch (Throwable t) {
                t.printStackTrace();
            } finally {
                System.exit(0);
            }
        } else {
            setup();
            System.exit(exitCode);
        }
    }

    static void redirectOutputToLog() throws IOException {
        if (Files.exists(LOG_FILE) && Files.size(LOG_FILE) > 500_000) {
            Files.move(LOG_FILE, APP_DIR.resolve("log.old.txt"), StandardCopyOption.REPLACE_EXISTING);
        }
        PrintStream log = new PrintStream(new FileOutputStream(LOG_FILE.toFile(), true), true, StandardCharsets.UTF_8);
        System.setOut(log);
        System.setErr(log);
        System.out.println("=== " + LocalDateTime.now().withNano(0) + " ===");
    }

    static void notifyUser(String text) {
        System.err.println(text);
        try {
            if (java.awt.GraphicsEnvironment.isHeadless() || !java.awt.SystemTray.isSupported()) {
                return;
            }
            java.awt.image.BufferedImage image =
                    new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D graphics = image.createGraphics();
            graphics.setColor(java.awt.Color.ORANGE);
            graphics.fillOval(1, 1, 14, 14);
            graphics.dispose();

            java.awt.SystemTray tray = java.awt.SystemTray.getSystemTray();
            java.awt.TrayIcon icon = new java.awt.TrayIcon(image, "StreakBot");
            tray.add(icon);
            icon.displayMessage("StreakBot", text, java.awt.TrayIcon.MessageType.WARNING);
            Thread.sleep(6000);
            tray.remove(icon);
        } catch (Exception ignored) {
        }
    }

    static void setup() throws Exception {
        Files.deleteIfExists(LOGIN_FAIL_FILE);
        clearSkipMarks();
        Scanner in = new Scanner(System.in, System.getProperty("stdin.encoding", Charset.defaultCharset().name()));

        loadRecipients();
        if (!RECIPIENTS.isEmpty()) {
            System.out.println("Сейчас в списке:");
            printRecipients(RECIPIENTS);
            if (askYesNo(in, "Оставить этот список и только обновить автозапуск?")) {
                finishSetup(in);
                return;
            }
        }

        Set<String> entered;
        while (true) {
            entered = readRecipients(in);
            if (entered.isEmpty()) {
                System.out.println("Список пуст, настройка отменена.");
                return;
            }
            System.out.println();
            System.out.println("Ваш список:");
            printRecipients(entered);
            if (askYesNo(in, "Всё верно?")) {
                break;
            }
            System.out.println("Хорошо, введите список заново.");
            System.out.println();
        }

        saveRecipients(entered);
        loadRecipients();
        finishSetup(in);
    }

    static Set<String> readRecipients(Scanner in) {
        System.out.println("Вводите имена друзей.");
        System.out.println("Чтобы закончить ввод нажмите Enter.");

        Set<String> result = new LinkedHashSet<>();
        while (true) {
            System.out.print("> ");
            if (!in.hasNextLine()) {
                break;
            }
            String line = in.nextLine();
            if (line.isBlank()) {
                break;
            }
            String name = parseLine(line);
            if (name == null) {
                continue;
            }
            if (name.contains("'")) {
                System.out.println("Имена с символом ' не поддерживаются, строка пропущена.");
                continue;
            }
            result.add(name);
        }
        return result;
    }

    static void printRecipients(Collection<String> recipients) {
        int number = 1;
        for (String name : recipients) {
            System.out.println("  " + number++ + ". " + name);
        }
    }

    static boolean askYesNo(Scanner in, String question) {
        while (true) {
            System.out.print(question + " (y/n): ");
            if (!in.hasNextLine()) {
                return false;
            }
            String answer = in.nextLine().trim().toLowerCase();
            if (answer.equals("д") || answer.equals("да") || answer.equals("y") || answer.equals("yes")) {
                return true;
            }
            if (answer.equals("н") || answer.equals("нет") || answer.equals("n") || answer.equals("no")) {
                return false;
            }
            System.out.println("Не понял ответ [" + answer + "]. Введите y или n.");
        }
    }

    static String parseLine(String line) {
        String text = line.replace("\uFEFF", "");
        int separator = text.indexOf(" | ");
        if (separator >= 0) {
            text = text.substring(0, separator);
        }
        text = text.trim();
        return text.isEmpty() ? null : text;
    }

    static void loadRecipients() throws IOException {
        RECIPIENTS.clear();
        if (!Files.exists(FRIENDS_FILE)) {
            return;
        }
        for (String line : Files.readAllLines(FRIENDS_FILE)) {
            String name = parseLine(line);
            if (name != null) {
                RECIPIENTS.add(name);
            }
        }
    }

    static void saveRecipients(Collection<String> recipients) throws IOException {
        Files.write(FRIENDS_FILE, recipients);
    }

    static void finishSetup(Scanner in) throws Exception {
        if (!registerAutostart()) {
            exitCode = 1;
            return;
        }
        System.out.println("Автозапуск включён.");

        if (askYesNo(in, "Выполнить первую отправку сейчас?")) {
            runDaily(false);
        }
    }

    static Path currentJar() {
        try {
            Path path = Paths.get(StreakBot.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return path.toString().toLowerCase().endsWith(".jar") ? path : null;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean registerAutostart() throws Exception {
        if (!System.getProperty("os.name").toLowerCase().contains("win")) {
            System.err.println("Автозапуск реализован только для Windows.");
            return false;
        }

        Path jar = currentJar();
        if (jar == null) {
            System.err.println("Автозапуск настраивается только при запуске из собранного JAR-файла.");
            return false;
        }

        String javaw = Paths.get(System.getProperty("java.home"), "bin", "javaw.exe").toString();
        String user = System.getenv("USERDOMAIN") + "\\" + System.getProperty("user.name");
        String arguments = "-jar \"" + jar + "\" --run";
        String workingDir = jar.getParent().toString();

        String xml = buildTaskXml(xmlEscape(user), xmlEscape(javaw), xmlEscape(arguments), xmlEscape(workingDir));
        writeUtf16(TASK_XML, xml);

        int code = exec("schtasks", "/create", "/tn", TASK_NAME, "/xml", TASK_XML.toString(), "/f");
        if (code != 0) {
            System.err.println("Не удалось создать задачу в Планировщике (код " + code
                    + "). Попробуйте запустить setup.bat от имени администратора.");
            return false;
        }
        return true;
    }

    static String buildTaskXml(String user, String command, String arguments, String workingDir) {
        return """
                <?xml version="1.0" encoding="UTF-16"?>
                <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
                  <RegistrationInfo>
                    <Description>StreakBot daily TikTok messages</Description>
                  </RegistrationInfo>
                  <Triggers>
                    <LogonTrigger>
                      <Enabled>true</Enabled>
                      <UserId>%1$s</UserId>
                    </LogonTrigger>
                    <EventTrigger>
                      <Enabled>true</Enabled>
                      <Subscription>&lt;QueryList&gt;&lt;Query Id="0" Path="System"&gt;&lt;Select Path="System"&gt;*[System[Provider[@Name='Microsoft-Windows-Power-Troubleshooter'] and EventID=1]]&lt;/Select&gt;&lt;/Query&gt;&lt;/QueryList&gt;</Subscription>
                    </EventTrigger>
                  </Triggers>
                  <Principals>
                    <Principal id="Author">
                      <UserId>%1$s</UserId>
                      <LogonType>InteractiveToken</LogonType>
                      <RunLevel>LeastPrivilege</RunLevel>
                    </Principal>
                  </Principals>
                  <Settings>
                    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
                    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
                    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
                    <StartWhenAvailable>true</StartWhenAvailable>
                    <ExecutionTimeLimit>PT1H</ExecutionTimeLimit>
                    <Enabled>true</Enabled>
                  </Settings>
                  <Actions Context="Author">
                    <Exec>
                      <Command>%2$s</Command>
                      <Arguments>%3$s</Arguments>
                      <WorkingDirectory>%4$s</WorkingDirectory>
                    </Exec>
                  </Actions>
                </Task>
                """.formatted(user, command, arguments, workingDir);
    }

    static String xmlEscape(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    static void writeUtf16(Path path, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_16LE);
        byte[] data = new byte[body.length + 2];
        data[0] = (byte) 0xFF;
        data[1] = (byte) 0xFE;
        System.arraycopy(body, 0, data, 2, body.length);
        Files.write(path, data);
    }

    static int exec(String... command) throws Exception {
        Process process = new ProcessBuilder(command).inheritIO().start();
        return process.waitFor();
    }

    static void runDaily(boolean background) throws Exception {
        loadRecipients();
        if (RECIPIENTS.isEmpty()) {
            System.err.println("Список друзей пуст.");
            exitCode = 1;
            return;
        }

        try {
            sendLoop(background);
        } finally {
            if (!SKIPPED.isEmpty()) {
                exitCode = 1;
            }
            if (background && !SKIPPED.isEmpty()) {
                notifyUser("Не найден чат: " + String.join(", ", SKIPPED)
                        + ". Проверьте имена: запустите setup.bat.");
            }
        }
    }

    static void sendLoop(boolean background) throws Exception {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            List<String> pending = pending();
            if (pending.isEmpty()) {
                printSummary();
                return;
            }

            if (background && loginFailedToday()) {
                System.out.println("Вход в TikTok не удался, пропускаю.");
                return;
            }

            try {
                System.out.println("Отправляю: " + pending);
                sendAll(pending, !background);
                Files.deleteIfExists(LOGIN_FAIL_FILE);
            } catch (NotLoggedInException e) {
                System.err.println(e.getMessage());
                exitCode = 1;
                if (background) {
                    markLoginFailure();
                    notifyUser(e.getMessage());
                }
                return;
            } catch (Exception e) {
                System.err.println("Попытка " + attempt + " не удалась: " + firstLine(e.getMessage()));
            }

            if (attempt < MAX_ATTEMPTS && !pending().isEmpty()) {
                Thread.sleep(RETRY_DELAY_SEC * 1000L);
            }
        }

        List<String> left = pending();
        if (left.isEmpty()) {
            printSummary();
        } else {
            System.err.println("Не удалось отправить: " + left);
            exitCode = 1;
        }
    }

    static boolean loginFailedToday() {
        try {
            return Files.exists(LOGIN_FAIL_FILE)
                    && LocalDate.now().toString().equals(Files.readString(LOGIN_FAIL_FILE).trim());
        } catch (IOException e) {
            return false;
        }
    }

    static void markLoginFailure() throws IOException {
        Files.writeString(LOGIN_FAIL_FILE, LocalDate.now().toString());
    }

    static void printSummary() throws IOException {
        List<String> skipped = skippedToday();
        String note = skipped.isEmpty() ? "" : " Пропущены сегодня (чат не найден): " + skipped;
        System.out.println("На сегодня всё отправлено." + note);
    }

    static Map<String, String> loadState() throws IOException {
        Map<String, String> state = new LinkedHashMap<>();
        if (!Files.exists(STATE_FILE)) {
            return state;
        }
        for (String line : Files.readAllLines(STATE_FILE)) {
            String[] parts = line.split("\t", 2);
            if (parts.length == 2) {
                state.put(parts[0], parts[1]);
            }
        }
        return state;
    }

    static void saveState(Map<String, String> state) throws IOException {
        List<String> lines = new ArrayList<>();
        state.forEach((name, value) -> lines.add(name + "\t" + value));
        Files.write(STATE_FILE, lines);
    }

    static void markSent(String friend) throws IOException {
        Map<String, String> state = loadState();
        state.put(friend, LocalDate.now().toString());
        saveState(state);
    }

    static void markSkipped(String friend) {
        try {
            Map<String, String> state = loadState();
            state.put(friend, "skip " + LocalDate.now());
            saveState(state);
        } catch (IOException ignored) {
        }
    }

    static void clearSkipMarks() throws IOException {
        Map<String, String> state = loadState();
        if (state.values().removeIf(value -> value.startsWith("skip "))) {
            saveState(state);
        }
    }

    static boolean anySentToday() throws IOException {
        String today = LocalDate.now().toString();
        for (Map.Entry<String, String> entry : loadState().entrySet()) {
            if (today.equals(entry.getValue()) && RECIPIENTS.contains(entry.getKey())) {
                return true;
            }
        }
        return false;
    }

    static List<String> skippedToday() throws IOException {
        String mark = "skip " + LocalDate.now();
        List<String> result = new ArrayList<>();
        loadState().forEach((name, value) -> {
            if (mark.equals(value) && RECIPIENTS.contains(name)) {
                result.add(name);
            }
        });
        return result;
    }

    static List<String> pending() throws IOException {
        Map<String, String> state = loadState();
        String today = LocalDate.now().toString();
        String skipMark = "skip " + today;
        List<String> result = new ArrayList<>();
        for (String friend : RECIPIENTS) {
            String value = state.get(friend);
            if (!today.equals(value) && !skipMark.equals(value)) {
                result.add(friend);
            }
        }
        return result;
    }

    static ChromeDriver newDriver() {
        ChromeOptions opts = new ChromeOptions();
        opts.addArguments("--user-data-dir=" + PROFILE_DIR.toAbsolutePath());
        opts.addArguments("--window-size=1280,900");
        if (startMinimized) {
            opts.addArguments("--start-minimized");
            opts.addArguments("--disable-backgrounding-occluded-windows");
            opts.addArguments("--disable-renderer-backgrounding");
            opts.addArguments("--disable-background-timer-throttling");
        }
        ChromeDriver driver = new ChromeDriver(opts);
        if (startMinimized) {
            try {
                driver.manage().window().minimize();
            } catch (Exception ignored) {
            }
        }
        return driver;
    }

    static boolean hasSession(WebDriver driver) {
        return driver.manage().getCookieNamed(SESSION_COOKIE) != null;
    }

    static boolean looksLoggedOut(WebDriver driver) {
        try {
            By loginUi = By.cssSelector("[data-e2e='top-login-button'], [data-e2e='login-modal'], #login-modal");
            for (WebElement element : driver.findElements(loginUi)) {
                if (element.isDisplayed()) {
                    return true;
                }
            }
            String text = driver.findElement(By.tagName("body")).getText().toLowerCase(Locale.ROOT);
            for (String phrase : LOGIN_PHRASES) {
                if (text.contains(phrase)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    static boolean showsLoginScreen(WebDriver driver, int seconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (looksLoggedOut(driver)) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }

    static boolean isLoggedIn(WebDriver driver) throws InterruptedException {
        return hasSession(driver)
                && !driver.getCurrentUrl().contains("/login")
                && !showsLoginScreen(driver, 4);
    }

    static void ensureLoggedIn(WebDriver driver, boolean interactive) throws InterruptedException {
        if (isLoggedIn(driver)) {
            return;
        }

        if (!interactive) {
            throw new NotLoggedInException("Не выполнен вход в TikTok.");
        }

        System.out.println("Вход не выполнен. Войдите в аккаунт в открывшемся окне, на это есть "
                + LOGIN_TIMEOUT_MIN + " мин.");
        waitForLogin(driver);
    }

    static void waitForLogin(WebDriver driver) throws InterruptedException {
        driver.get(LOGIN_URL);

        long deadline = System.currentTimeMillis() + LOGIN_TIMEOUT_MIN * 60_000L;
        try {
            while (System.currentTimeMillis() < deadline) {
                if (hasSession(driver) && !driver.getCurrentUrl().contains("/login")) {
                    Thread.sleep(3000);
                    System.out.println("Вход выполнен.");
                    driver.get(MESSAGES_URL);
                    return;
                }
                Thread.sleep(2000);
            }
        } catch (NoSuchWindowException e) {
            throw new NotLoggedInException("Окно закрыто до входа в аккаунт.");
        }
        throw new NotLoggedInException("Вход не выполнен за " + LOGIN_TIMEOUT_MIN + " мин.");
    }

    static void sendAll(List<String> friends, boolean interactive) throws Exception {
        System.out.println("Открываю Chrome...");
        ChromeDriver driver = newDriver();
        System.out.println("Chrome открыт.");
        try {
            WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(30));
            driver.get(MESSAGES_URL);
            ensureLoggedIn(driver, interactive);

            List<String> notFound;
            try {
                notFound = sendBatch(driver, wait, friends);
            } catch (NotLoggedInException e) {
                if (!interactive) {
                    throw e;
                }
                System.out.println(e.getMessage() + " Войдите в аккаунт в открывшемся окне.");
                waitForLogin(driver);
                List<String> remaining = new ArrayList<>(friends);
                remaining.retainAll(pending());
                notFound = sendBatch(driver, wait, remaining);
            }

            if (!notFound.isEmpty() && notFound.size() == friends.size() && !anySentToday()) {
                if (!interactive) {
                    throw new NotLoggedInException(
                            "Не найден ни один чат: похоже, вход не выполнен или имена указаны неверно.");
                }
                System.out.println("Не найден ни один чат. Возможно, сессия устарела: войдите в аккаунт в окне Chrome.");
                waitForLogin(driver);
                notFound = sendBatch(driver, wait, notFound);
            }

            for (String friend : notFound) {
                SKIPPED.add(friend);
                markSkipped(friend);
                System.err.println("Пропускаю " + friend);
            }
        } finally {
            driver.quit();
        }
    }

    static List<String> sendBatch(ChromeDriver driver, WebDriverWait wait, List<String> friends) {
        List<String> notFound = new ArrayList<>();
        for (String friend : friends) {
            try {
                sendTo(driver, wait, friend);
                markSent(friend);
                System.out.println("Отправлено: " + friend);
            } catch (ChatNotFoundException e) {
                notFound.add(friend);
                System.err.println("Чат не найден: " + friend + " (" + e.getMessage() + ")");
                if (looksLoggedOut(driver)) {
                    printVisibleText(driver);
                    throw new NotLoggedInException("Вход в TikTok не выполнен: на странице окно входа.");
                }
            } catch (Exception e) {
                System.err.println("Не удалось отправить " + friend + ": " + firstLine(e.getMessage()));
                printVisibleText(driver);
            }
        }
        return notFound;
    }

    static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int end = text.indexOf('\n');
        return end < 0 ? text : text.substring(0, end);
    }

    static void printVisibleText(WebDriver driver) {
        try {
            String text = driver.findElement(By.tagName("body")).getText().replace("\n", " | ");
            System.err.println("Текст на странице: " + text.substring(0, Math.min(text.length(), 600)));
        } catch (Exception ignored) {
        }
    }

    static void sendTo(WebDriver driver, WebDriverWait wait, String friend) throws InterruptedException {
        driver.get(MESSAGES_URL);

        WebElement chat = findChat(driver, friend);
        click(driver, chat);

        By input = By.cssSelector("[data-e2e='message-input-area'] [contenteditable='true'], div[contenteditable='true']");
        WebElement box = wait.until(ExpectedConditions.elementToBeClickable(input));
        click(driver, box);
        box.sendKeys(MESSAGE);
        box.sendKeys(Keys.ENTER);
        waitUntilSent(box);
    }

    static void waitUntilSent(WebElement box) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 4000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (box.getText().isBlank()) {
                    break;
                }
            } catch (StaleElementReferenceException e) {
                break;
            }
            Thread.sleep(200);
        }
        Thread.sleep(800);
    }

    static WebElement findChat(WebDriver driver, String friend) throws InterruptedException {
        By chat = By.xpath("//*[text()[contains(., '" + friend + "')]]");
        long deadline = System.currentTimeMillis() + CHAT_SEARCH_TIMEOUT_SEC * 1000L;
        int total = 0;

        while (System.currentTimeMillis() < deadline) {
            List<WebElement> found = driver.findElements(chat);
            total = found.size();
            for (WebElement element : found) {
                try {
                    if (element.isDisplayed()) {
                        return element;
                    }
                } catch (StaleElementReferenceException ignored) {
                }
            }
            Thread.sleep(500);
        }

        throw new ChatNotFoundException("чат не найден за " + CHAT_SEARCH_TIMEOUT_SEC
                + " сек. (совпадений на странице: " + total + ")");
    }

    static void click(WebDriver driver, WebElement element) {
        JavascriptExecutor js = (JavascriptExecutor) driver;
        js.executeScript("arguments[0].scrollIntoView({block: 'center'});", element);
        try {
            element.click();
        } catch (WebDriverException e) {
            js.executeScript("arguments[0].click(); arguments[0].focus();", element);
        }
    }
}