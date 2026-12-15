class ScannerProbe {
    public static void main(String[] args) throws Exception {
        var pattern = Class.forName("org.safere.Pattern");
        var providers = Class.forName("org.safere.VectorScanProviders");
        var selected = providers.getDeclaredField("SELECTED");
        selected.setAccessible(true);
        var provider = selected.get(null);
        System.out.println(pattern.getProtectionDomain().getCodeSource().getLocation());
        System.out.println(provider == null ? "SWAR default" : provider.getClass().getName());
        if ((provider != null) != args[0].equals("vector")) throw new AssertionError();
    }
}
