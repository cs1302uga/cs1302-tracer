import java.util.function.IntUnaryOperator;

public class StaticLambdaIdentity {
    static IntUnaryOperator K = x -> x * 5, H = x -> x - 1;
    static IntUnaryOperator T = x -> x + 10;
    static { T = K; }
    static IntUnaryOperator F = x -> x + 1;

    public static void main(String[] args) {
        IntUnaryOperator original = F;
        F = new Twice();
        F = H;
        F = null;
        H = K;
        F = original;
        System.out.println(F.applyAsInt(1) + " " + H.applyAsInt(1) + " " + T.applyAsInt(1));
    }
}

class Twice implements IntUnaryOperator {
    public int applyAsInt(int x) {
        return 2 * x;
    }
}
