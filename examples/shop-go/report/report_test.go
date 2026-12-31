package report_test

import (
	"os"
	"strings"
	"testing"

	"shop-go/cart"
	"shop-go/price"
	"shop-go/report"
)

func TestMain(m *testing.M) {
	setup()
	os.Exit(m.Run())
}

func setup() {
	_ = report.Template
}

func TestRender(t *testing.T) {
	c := cart.Cart{Items: []price.Item{{Name: "tea", Cents: 100, Quantity: 2}}}
	if got := report.Render(c); got == "" {
		t.Fatal("empty render")
	}
}

func TestTemplateEmbed(t *testing.T) {
	if report.Template == "" {
		t.Fatal("template is not embedded")
	}
}

func TestReceiptLiteral(t *testing.T) {
	b, err := os.ReadFile("testdata/receipt.txt")
	if err != nil || len(b) == 0 {
		t.Fatalf("read: %v", err)
	}
}

func TestReceiptComputed(t *testing.T) {
	name := strings.TrimSpace(os.Getenv("SHOP_RECEIPT"))
	if name == "" {
		name = "receipt.txt"
	}
	b, err := os.ReadFile("testdata/" + name)
	if err != nil || len(b) == 0 {
		t.Fatalf("read: %v", err)
	}
}
