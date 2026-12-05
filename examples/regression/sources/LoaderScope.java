import java.net.URL;
import java.net.URLClassLoader;

public class LoaderScope {
    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            return;
        }
        Counter.value = 7;
        Class.forName("Counter", true, foreign());
        Class.forName("LoaderScope", true, foreign()).getMethod("main", String[].class)
                .invoke(null, (Object) new String[] {"again"});
        System.out.println(Counter.value);
    }

    static URLClassLoader foreign() {
        return new URLClassLoader(new URL[] {LoaderScope.class.getProtectionDomain().getCodeSource().getLocation()},
                ClassLoader.getPlatformClassLoader());
    }
}

class Counter {
    static int value = 1;
    static {
        System.out.println("init " + value);
    }
}
