import java.util.ArrayList;
import java.util.Comparator;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;

public class StaticMethodRef {
    static String STR = "abc";
    static IntUnaryOperator ABS = Math::abs;
    static Comparator<Integer> CMP = Integer::compareTo;
    static Supplier<ArrayList<String>> LIST = ArrayList::new;
    static IntFunction<int[]> ARR = int[]::new;
    static IntSupplier LEN = STR::length;
    static Consumer<String> OUT = System.out::println;

    public static void main(String[] args) {
        IntUnaryOperator original = ABS;
        ABS = new Neg();
        int neg = ABS.applyAsInt(3);
        ABS = null;
        ABS = original;
        STR = "longer";
        OUT.accept(neg + " " + ABS.applyAsInt(-4) + " " + CMP.compare(1, 2) + " "
                + LIST.get().size() + " " + LEN.getAsInt());
    }
}

class Neg implements IntUnaryOperator {
    public int applyAsInt(int x) {
        return -x;
    }
}
