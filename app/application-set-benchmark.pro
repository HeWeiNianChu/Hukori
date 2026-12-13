# Only the isolated benchmark profile adds this entry. Production methods are
# optimized normally together with their fixture callsites, within the target DEX.
-keep class com.hewei.hukori.validation.ApplicationSetBenchmark {
    public static java.lang.String measure();
}
