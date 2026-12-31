package cn.xianhua.pocketkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Host unit and contract probe for {@link PredictiveBackBridge} and its integration with
 * {@link ManagerActivity}, {@code MtTheme}, {@code MtCodeEditor}, and {@code MtHexEditor}.
 */
public final class PredictiveBackBridgeTest {
    @Test
    public void verifyPredictiveBackBridge() throws Exception {
        main(new String[0]);
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length == 0 ? TestPaths.repoRoot() : Path.of(args[0]);
        testSyncIsNoopBelowApi33();
        testSyncDynamicLifecycleOnApi33();
        testContracts(root);
        System.out.println("PredictiveBackBridgeTest PASS: sync-api26-32-noop/sync-api33-dynamic-lifecycle/manager-dynamic-sync/mt-dialog-bridge/no-manifest-opt-out");
    }

    private static void testSyncIsNoopBelowApi33() {
        AtomicInteger registrations = new AtomicInteger();
        PredictiveBackBridge.Handle handle = PredictiveBackBridge.sync(
                false,
                PredictiveBackBridge.Handle.NOOP,
                true,
                () -> {
                    registrations.incrementAndGet();
                    return () -> {};
                });
        require(handle == PredictiveBackBridge.Handle.NOOP, "API < 33 sync returns NOOP");
        require(registrations.get() == 0, "API < 33 sync never registers");
    }

    private static void testSyncDynamicLifecycleOnApi33() {
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger unregistrations = new AtomicInteger();

        // Starts unregistered at root when not busy
        PredictiveBackBridge.Handle h = PredictiveBackBridge.sync(
                true, PredictiveBackBridge.Handle.NOOP, false,
                () -> {
                    registrations.incrementAndGet();
                    return unregistrations::incrementAndGet;
                });
        require(h == PredictiveBackBridge.Handle.NOOP, "idle at root stays unregistered");
        require(registrations.get() == 0 && unregistrations.get() == 0, "no callbacks created while idle at root");

        // Enter nested directory or become busy -> registers once
        h = PredictiveBackBridge.sync(
                true, h, true,
                () -> {
                    registrations.incrementAndGet();
                    return unregistrations::incrementAndGet;
                });
        require(h != PredictiveBackBridge.Handle.NOOP, "nested/busy state registers handle");
        require(registrations.get() == 1 && unregistrations.get() == 0, "registered once");

        // Repeated true sync -> keeps existing registration without duplicating
        PredictiveBackBridge.Handle same = PredictiveBackBridge.sync(
                true, h, true,
                () -> {
                    registrations.incrementAndGet();
                    return unregistrations::incrementAndGet;
                });
        require(same == h, "repeated intercept keeps existing handle");
        require(registrations.get() == 1 && unregistrations.get() == 0, "no duplicate registration");

        // Return to root with empty backStack and idle -> unregisters
        h = PredictiveBackBridge.sync(
                true, h, false,
                () -> {
                    registrations.incrementAndGet();
                    return unregistrations::incrementAndGet;
                });
        require(h == PredictiveBackBridge.Handle.NOOP, "root + idle unregisters handle");
        require(registrations.get() == 1 && unregistrations.get() == 1, "unregistered once");

        // Unregistering NOOP again does nothing
        h = PredictiveBackBridge.unregister(h);
        require(h == PredictiveBackBridge.Handle.NOOP, "unregister NOOP returns NOOP");
        require(unregistrations.get() == 1, "unregister NOOP is idempotent");

        // Becoming busy again -> re-registers cleanly
        h = PredictiveBackBridge.sync(
                true, h, true,
                () -> {
                    registrations.incrementAndGet();
                    return unregistrations::incrementAndGet;
                });
        require(registrations.get() == 2 && unregistrations.get() == 1, "re-registered cleanly");

        // Activity onStop -> unregisters cleanly
        h = PredictiveBackBridge.unregister(h);
        require(h == PredictiveBackBridge.Handle.NOOP, "onStop unregister returns NOOP");
        require(unregistrations.get() == 2, "onStop unregisters active handle");
    }

    private static void testContracts(Path root) throws Exception {
        String manifest = read(root, "app/src/main/AndroidManifest.xml");
        String manager = read(root, "app/src/main/java/cn/xianhua/pocketkit/ManagerActivity.java");
        String theme = read(root, "app/src/main/java/cn/xianhua/pocketkit/mtkit/MtTheme.java");
        String codeEditor = read(root, "app/src/main/java/cn/xianhua/pocketkit/mtkit/MtCodeEditor.java");
        String hexEditor = read(root, "app/src/main/java/cn/xianhua/pocketkit/mtkit/MtHexEditor.java");

        require(!manifest.contains("enableOnBackInvokedCallback=\"false\""),
                "Manifest must not opt out of predictive back");

        require(manager.contains("@SuppressLint(\"GestureBackNavigation\")"),
                "ManagerActivity keeps GestureBackNavigation suppression for API 26-32");
        require(manager.contains("PredictiveBackBridge.sync("),
                "ManagerActivity dynamically syncs API 33+ back interception");
        require(manager.contains("PredictiveBackBridge.unregister(backHandle)"),
                "ManagerActivity unregisters callback in onStop");
        require(manager.contains("protected void onStart()"),
                "ManagerActivity overrides onStart");
        require(manager.contains("protected void onStop()"),
                "ManagerActivity overrides onStop");
        require(manager.contains("handleBackNavigation()"),
                "ManagerActivity shares one back handler across API levels");

        require(theme.contains("PredictiveBackBridge.BackInterceptor onBack"),
                "MtTheme.createFullscreenDialog accepts optional BackInterceptor");
        require(theme.contains("PredictiveBackBridge.attachDialog(dialog, onBack)"),
                "MtTheme.createFullscreenDialog wires PredictiveBackBridge.attachDialog");
        require(theme.contains("backHandle.unregister()"),
                "MtTheme.createFullscreenDialog unregisters back handle on dismiss");
        require(theme.indexOf("dialog.setContentView(") < theme.indexOf("window.getInsetsController()"),
                "MtTheme.createFullscreenDialog preserves setContentView before WindowInsetsController");

        require(!codeEditor.contains("dialog.setOnKeyListener"),
                "MtCodeEditor migrates away from direct dialog.setOnKeyListener");
        require(codeEditor.contains("theme.createFullscreenDialog(host, root, ioWorker::shutdownNow, () -> {"),
                "MtCodeEditor uses MtTheme.createFullscreenDialog back hook");

        require(!hexEditor.contains("dialog.setOnKeyListener"),
                "MtHexEditor migrates away from direct dialog.setOnKeyListener");
        require(hexEditor.contains("theme.createFullscreenDialog(host, root, this::release, () -> {"),
                "MtHexEditor uses MtTheme.createFullscreenDialog back hook");
    }

    private static String read(Path root, String relative) throws Exception {
        return new String(Files.readAllBytes(root.resolve(relative)), StandardCharsets.UTF_8);
    }

    private static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
