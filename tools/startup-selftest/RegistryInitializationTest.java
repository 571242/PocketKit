package cn.xianhua.pocketkit;
import android.content.Context;
import android.content.res.AssetManager;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** JVM reflection boundaries only; Android logging/JSON dependencies are host stubs. */
public class RegistryInitializationTest {
    static int count;
    static int lazyTrapInits;
    static int lazyTrapSupportsCalls;
    static void check(boolean value){if(!value)throw new AssertionError("assertion "+count);count++;}
    static ToolRegistry.Entry entry(String module)throws Exception {
        return new ToolRegistry.Entry(new JSONObject(Map.of("id","test","name","test","category","test","module",module)));
    }
    public static class Healthy {
        public static boolean supports(String id){return true;}
        public static String limitation(String id){return "actual module";}
    }
    public static class LazyTrap {
        static { lazyTrapInits++; }
        public static boolean supports(String id){lazyTrapSupportsCalls++; return true;}
        public static String limitation(String id){return "lazy module";}
    }
    public static class Broken {
        static { if(System.nanoTime()!=0)throw new NoClassDefFoundError("synthetic absent runtime class"); }
        public static boolean supports(String id){return true;}
        public static String limitation(String id){return "never";}
    }
    public static class NoMethods {}
    public static class Exhausted {
        static { if(System.nanoTime()!=0)throw new OutOfMemoryError("synthetic; no actual allocation"); }
    }
    public static void main(String[] args)throws Exception {
        ToolRegistry.Entry good=entry("RegistryInitializationTest$Healthy");good.refresh();
        check(good.ready);check(good.limitation.equals("actual module"));
        ToolRegistry.Entry broken=entry("RegistryInitializationTest$Broken");broken.refresh();
        check(!broken.ready);check(broken.limitation.contains("NoClassDefFoundError"));check(broken.limitation.contains("其他工具"));
        ToolRegistry.Entry again=entry("RegistryInitializationTest$Broken");again.refresh();check(!again.ready);check(again.limitation.contains("模块加载失败"));
        ToolRegistry.Entry missing=entry("MissingTestModule");missing.refresh();check(!missing.ready);
        ToolRegistry.Entry absentMethods=entry("RegistryInitializationTest$NoMethods");absentMethods.refresh();check(!absentMethods.ready);check(absentMethods.limitation.contains("NoSuchMethodException"));
        try {entry("RegistryInitializationTest$Exhausted").refresh();throw new AssertionError("initializer OOM swallowed");}
        catch(OutOfMemoryError expected){count++;}
        good.refresh();check(good.ready);

        // Regression test: ToolRegistry.load() must not eagerly load or reflect on module classes.
        String manifest = "[{\"id\":\"lazy1\",\"name\":\"Lazy\",\"category\":\"Test\",\"module\":\"RegistryInitializationTest$LazyTrap\"},"
                + "{\"id\":\"broken1\",\"name\":\"Broken\",\"category\":\"Test\",\"module\":\"RegistryInitializationTest$Broken\"}]";
        Context stubContext = new Context() {
            @Override public AssetManager getAssets() {
                return new AssetManager() {
                    @Override public InputStream open(String name) {
                        return new ByteArrayInputStream(manifest.getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        };
        List<ToolRegistry.Entry> loaded = ToolRegistry.load(stubContext);
        check(loaded.size() == 2);
        check(lazyTrapInits == 0);
        check(lazyTrapSupportsCalls == 0);
        check(loaded.get(0).ready);
        check(loaded.get(1).ready);

        // On-demand verification probes once and caches result.
        check(loaded.get(0).ensureReady());
        check(lazyTrapInits == 1);
        check(lazyTrapSupportsCalls == 1);
        check(loaded.get(0).limitation.equals("lazy module"));
        check(loaded.get(0).ensureReady());
        check(lazyTrapSupportsCalls == 1);

        // Broken module fails on demand without crashing and caches failure.
        check(!loaded.get(1).ensureReady());
        check(!loaded.get(1).ready);
        check(loaded.get(1).limitation.contains("NoClassDefFoundError"));
        check(!loaded.get(1).ensureReady());

        System.out.println("PASS: "+count+" actual ToolRegistry refresh assertions; JVM host dependency stubs, not Android startup validation");
    }
}
