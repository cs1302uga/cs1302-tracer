public class StaticOrder {
    static int counter = 1;
    public static void main(String[] args) {
        Visa.charge();
        PayPal.charge();
        Zeta.touch();
        Alpha.touch();
        System.out.println(counter);
    }
    static class Zeta  { static int Z = 26; static void touch() { } }
    static class Alpha { static int A = 1;  static void touch() { } }
}
abstract class PaymentProcessor { static double FEE_PERCENTAGE = 2.5; }
class Visa extends PaymentProcessor { static int NETWORK = 4; static void charge() { } }
class PayPal extends PaymentProcessor { static int LABEL = 7; static void charge() { } }
