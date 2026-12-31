package demo;

public class Calculator {
    public int add(int a, int b) {
        return normalize(a + b);
    }

    public int multiply(int a, int b) {
        return normalize(a * b);
    }

    int normalize(int x) {
        if (x < 0) return 0;
        return x;
    }
}
