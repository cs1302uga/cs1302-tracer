import java.util.function.IntUnaryOperator;

public class StaticLambdaScope {
    static class Inner { static IntUnaryOperator F = x -> x + 1; }
    interface Ops {
        IntUnaryOperator G = x -> x + 2;
        class InOps { static IntUnaryOperator H = x -> x + 3; }
    }
    enum Mode { ON; static IntUnaryOperator M = x -> x + 4; }
    record Pair(int v) { static IntUnaryOperator R = x -> x + 5; }
    @interface Tag { IntUnaryOperator A = x -> x + 6; }
    static class Util { static IntUnaryOperator F = x -> x - 1; }

    public static void main(String[] args) {
        int nested = Inner.F.applyAsInt(0) + Ops.G.applyAsInt(0) + Ops.InOps.H.applyAsInt(0)
                + Mode.M.applyAsInt(0) + Pair.R.applyAsInt(0) + Tag.A.applyAsInt(0);
        int top = TopOps.T.applyAsInt(0) + TopMode.N.applyAsInt(0) + TopPair.Q.applyAsInt(0);
        int util = Util.F.applyAsInt(0) + UtilProbe.touch();
        System.out.println(nested + " " + top + " " + util);
    }
}
interface TopOps { IntUnaryOperator T = x -> x + 7; }
enum TopMode { OFF; static IntUnaryOperator N = x -> x + 8; }
record TopPair(int v) { static IntUnaryOperator Q = x -> x + 9; }
class Twice implements IntUnaryOperator {
    public int applyAsInt(int x) { return 2 * x; }
}
class Util { static IntUnaryOperator F = new Twice(); }
class UtilProbe { static int touch() { return Util.F.applyAsInt(1); } }
