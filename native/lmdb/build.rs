fn main() {
    cc::Build::new().files(["vendor/mdb.c", "vendor/midl.c"]).include("vendor")
        .define("MDB_MAXKEYSIZE", "0").flag_if_supported("-w").compile("lmdb");
    println!("cargo:rerun-if-changed=vendor");
}
