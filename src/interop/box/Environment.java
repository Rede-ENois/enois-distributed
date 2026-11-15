package box;

public final class Environment {
    private Environment() {}
    public static String text(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }
    public static int number(String name, int fallback, int min, int max) {
        String value = text(name, Integer.toString(fallback));
        try {
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) return number;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("BOX001: " + name + " must be between " + min + " and " + max);
    }
}
