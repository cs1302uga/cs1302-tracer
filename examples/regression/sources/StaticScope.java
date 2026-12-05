import java.util.function.IntUnaryOperator;

public class StaticScope {
    public static void main(String[] args) {
        MyEx.touch();
        Worker.touch();
        Both.touch();
        int hidden = Child.X + Base.X + Child.P + Base.peek();
        int lambdas = Child.F.applyAsInt(1) + Base.F.applyAsInt(1);
        System.out.println(hidden + " " + lambdas + " " + (I1.K + I2.K + Both.S));
    }
}
class Base {
    static int X = 1;
    private static int P = 1;
    static IntUnaryOperator F = x -> x + 100;
    static int peek() { return P; }
}
class Child extends Base {
    static int X = 2;
    static int P = 2;
    static IntUnaryOperator F = x -> x * 2;
}
interface I1 { int K = 1; }
interface I2 { int K = 2; }
class Both implements I1, I2 { static int S = 3; static void touch() { } }
class MyEx extends Exception { static int OWN = 4; static void touch() { } }
class Worker extends Thread { static int OWN = 5; static void touch() { } }
