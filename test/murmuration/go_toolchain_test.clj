(ns murmuration.go-toolchain-test
  "murmuration.run on a copy of examples/shop-go with the real analyzer and the
  real go test. Without a go program each test prints one line and passes; in CI
  a missing go is an error."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [murmuration.adapter.baseline :as baseline]
            [murmuration.go-shop :as shop]
            [murmuration.run :as run]))

(defn- shop!
  "A committed copy of examples/shop-go with `extra` files, set up for the
  analyzer at the path `analyzer`."
  [analyzer extra]
  (shop/copy! (assoc extra "murmuration.edn" (pr-str {:analyzer [analyzer]}))))

(defn- go-run
  "murmuration.run with `args` in `root`: {:code :out :err :ran}, `ran` being
  the names of the top-level tests that go test says it started."
  [root & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        code (binding [*out* out *err* err]
               (shell/with-sh-env (:env @shop/go-env)
                 (run/execute (run/options args) root)))]
    {:code code :out (str out) :err (str err)
     :ran (set (map second (re-seq #"(?m)^=== RUN   (\w+)$" (str out))))}))

(defn- edit! [{:keys [root files]} path from to]
  (assert (str/includes? (files path) from))
  (shop/put-file! root path (str/replace (files path) from to)))

(def ^:private every-test
  #{"TestTotal" "TestLineTotal" "TestWithTax" "TestTaxBasisPoints" "TestDiscount"
    "TestRender" "TestTemplateEmbed" "TestReceiptLiteral" "TestReceiptComputed"})

(deftest from-one-green-run-to-the-next
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root files] :as shop} (shop! analyzer {})]
      (testing "the first run runs everything, the next one nothing"
        (let [r (go-run root)]
          (is (= [0 every-test] ((juxt :code :ran) r)) (:err r)))
        (is (str/starts-with? (:go-version (baseline/load root)) "go version go"))
        (is (= [0 #{}] ((juxt :code :ran) (go-run root)))))
      (testing "one edit, tests of three packages"
        (edit! shop "price/price.go" "(cents*TaxBasisPoints)/10000" "cents*TaxBasisPoints/10000")
        (is (= [0 #{"TestTotal" "TestWithTax" "TestRender" "TestReceiptComputed"}]
               ((juxt :code :ran) (go-run root)))))
      (testing "a changed testdata file"
        (shop/put-file! root "report/testdata/receipt.txt" "total 999\n")
        (is (= [0 #{"TestReceiptLiteral" "TestReceiptComputed"}]
               ((juxt :code :ran) (go-run root)))))
      (testing "a changed go.mod"
        (shop/put-file! root "go.mod" (str (files "go.mod") "\n// touched\n"))
        (let [r (go-run root)]
          (is (= [0 every-test] ((juxt :code :ran) r)))
          (is (str/includes? (:out r) "go.mod"))))
      (testing "other tags"
        (let [r (go-run root "--tags" "integration")]
          (is (= [0 (conj every-test "TestIntegrationTotal")] ((juxt :code :ran) r)))
          (is (str/includes? (:out r) "the baseline tags changed: +tag integration")))
        (is (= [0 #{}] ((juxt :code :ran) (go-run root "--tags" "integration"))))))))

(deftest a-fault-behind-an-interface-of-another-package
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root] :as shop}
          (shop! analyzer
                 {"promo/promo.go"
                  (str "package promo\n\nimport \"shop-go/price\"\n\ntype half struct{}\n\n"
                       "func (half) Off(cents int) int { return cents / 2 }\n\n"
                       "// Best is the best discount of the day.\n"
                       "func Best() price.Discount { return half{} }\n")
                  "checkout/checkout.go"
                  (str "package checkout\n\nimport \"shop-go/price\"\n\n"
                       "func Pay(d price.Discount, cents int) int { return d.Off(cents) }\n")
                  "checkout/checkout_test.go"
                  (str "package checkout\n\nimport (\n\t\"testing\"\n\n\t\"shop-go/promo\"\n)\n\n"
                       "func TestPay(t *testing.T) {\n"
                       "\tif got := Pay(promo.Best(), 100); got != 50 {\n\t\tt.Fatalf(\"got %d\", got)\n\t}\n}\n")})
          _ (is (= 0 (:code (go-run root))))
          before (baseline/load root)]
      (edit! shop "promo/promo.go" "cents / 2" "cents / 4")
      (dotimes [_ 2]
        (let [r (go-run root)]
          (is (= 1 (:code r)) "it fails, and fails again: a red run is not recorded")
          (is (contains? (:ran r) "TestPay"))
          (is (not (contains? (:ran r) "TestWithTax")))
          (is (str/includes? (:out r) "got 25") "the message of the test is printed")
          (is (= before (baseline/load root))))))))

(deftest a-path-that-a-bare-return-hands-to-a-library
  (when-let [analyzer (shop/build-analyzer!)]
    (doseq [[what golden call]
            [["one result"
              "func golden() (path string) { path = \"testdata/a.txt\"; return }"
              "lib.Load(golden())"]
             ["two results"
              "func golden() (path string, err error) { path = \"testdata/a.txt\"; return }"
              "func() string { path, _ := golden(); return lib.Load(path) }()"]
             ["a directory"
              "func golden() (dir string) { dir = \"testdata\"; return }"
              "lib.Load(golden() + \"/a.txt\")"]]]
      (testing what
        (let [root (shop/module!
                    analyzer
                    {"go.mod" "module m\n\ngo 1.24\n\nrequire example.com/lib v1.0.0\n"
                     "vendor/modules.txt" "# example.com/lib v1.0.0\n## explicit; go 1.24\nexample.com/lib\n"
                     "vendor/example.com/lib/lib.go"
                     (str "package lib\n\nimport \"os\"\n\n"
                          "func Load(path string) string { b, _ := os.ReadFile(path); return string(b) }\n")
                     "m.go" "package m\n"
                     "testdata/a.txt" "a\n"
                     "m_test.go"
                     (shop/test-file "m" ["example.com/lib"]
                                     golden
                                     "func TestOther(t *testing.T) {}"
                                     "func TestGolden(t *testing.T) {"
                                     (str "\tif got := " call "; got != \"a\\n\" { t.Fatalf(\"got %q\", got) }")
                                     "}")})]
          (is (= [0 #{"TestGolden" "TestOther"}] ((juxt :code :ran) (go-run root))))
          (shop/put-file! root "testdata/a.txt" "b\n")
          (dotimes [_ 2]
            (is (= [1 #{"TestGolden"}] ((juxt :code :ran) (go-run root)))
                "red as in go test, and red again")))))))

(deftest a-panic-names-the-tests-it-kept-from-running
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root]} (shop! analyzer {})]
      (shop/put-file! root "cart/a_test.go"
                      (str "package cart\n\nimport \"testing\"\n\n"
                           "func TestPanics(t *testing.T) { panic(\"boom\") }\n"))
      (let [r (go-run root)]
        (is (= 1 (:code r)))
        (is (str/includes? (:out r) "boom"))
        (is (str/includes? (:err r) "go test did not run the selected test: shop-go/cart.TestTotal\n"))
        (is (contains? (:ran r) "TestWithTax") "the other packages still run")
        (is (nil? (baseline/load root)))))))

(deftest a-test-that-does-not-end-in-time-is-red
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root]} (shop! analyzer
                                {"cart/a_test.go"
                                 (shop/test-file "cart" ["time"]
                                                 "func TestHangs(t *testing.T) { time.Sleep(time.Hour) }")})]
      (shop/put-file! root "murmuration.edn" (pr-str {:analyzer [analyzer] :go-flags ["-timeout=5s"]}))
      (dotimes [_ 2]
        (let [r (go-run root)]
          (is (= 1 (:code r)) (:err r))
          (is (contains? (:ran r) "TestHangs"))
          (is (str/includes? (:out r) "test timed out after 5s"))
          (is (nil? (baseline/load root)) "it is not recorded, so it runs again"))))))

(deftest skipped-tests-and-examples
  (when-let [analyzer (shop/build-analyzer!)]
    (let [{:keys [root]} (shop! analyzer
                                {"cart/more_test.go"
                                 (str "package cart\n\nimport (\n\t\"fmt\"\n\t\"testing\"\n)\n\n"
                                      "func TestLater(t *testing.T) { t.Skip(\"later\") }\n\n"
                                      "func Example_compiled() { fmt.Println(\"x\") }\n\n"
                                      "func Example_checked() {\n\tfmt.Println(\"x\")\n\t// Output: x\n}\n")})
          r (go-run root)]
      (is (= 0 (:code r)) (str "an example without Output is no missing test: " (:err r)))
      (is (= (conj every-test "TestLater" "Example_checked") (:ran r)))
      (is (= [0 #{"TestLater"}] ((juxt :code :ran) (go-run root)))
          "the test that skipped itself is all that is left to run"))))
