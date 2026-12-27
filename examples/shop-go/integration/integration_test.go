//go:build integration

package integration

import (
	"testing"

	"shop-go/cart"
	"shop-go/price"
)

func TestIntegrationTotal(t *testing.T) {
	c := cart.Cart{Items: []price.Item{{Name: "tea", Cents: 100, Quantity: 2}}}
	if c.Total() == 0 {
		t.Fatal("zero total")
	}
}
