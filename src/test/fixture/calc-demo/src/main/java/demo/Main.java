package demo;

public class Main {
    public static void main(String[] args) {
        Calculator calc = new Calculator();
        int s = calc.add(2, 3);
        int p = calc.multiply(s, 4);
        System.out.println(s + " " + p);
    }
}
