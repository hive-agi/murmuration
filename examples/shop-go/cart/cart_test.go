package cart

import (
	"testing"

	"shop-go/price"
)

func TestTotal(t *testing.T) {
	c := Cart{Items: []price.Item{{Name: "tea", Cents: 100, Quantity: 2}}}
	if got := c.Total(); got != 222 {
		t.Fatalf("got %d", got)
	}
}
