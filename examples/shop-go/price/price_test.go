package price

import "testing"

func TestLineTotal(t *testing.T) {
	got, err := LineTotal(Item{Name: "tea", Cents: 100, Quantity: 2})
	if err != nil || got != 200 {
		t.Fatalf("got %d, %v", got, err)
	}
}

func TestWithTax(t *testing.T) {
	if got := WithTax(200); got != 222 {
		t.Fatalf("got %d", got)
	}
}

func TestTaxBasisPoints(t *testing.T) {
	if TaxBasisPoints != 1100 || Currency == "" {
		t.Fatal("unexpected defaults")
	}
}

func TestDiscount(t *testing.T) {
	var d Discount = TenPercentOff{}
	if d.Off(100) != 90 {
		t.Fatalf("got %d", d.Off(100))
	}
	var f Discount = FlatOff{Cents: 15}
	if f.Off(100) != 85 {
		t.Fatalf("got %d", f.Off(100))
	}
}
