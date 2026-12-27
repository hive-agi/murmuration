// Package report formats carts for printing.
package report

import (
	_ "embed"
	"fmt"
	"os"
	"strings"

	"shop-go/cart"
	"shop-go/price"
)

//go:embed template.txt
var Template string

func init() {
	_ = os.Getenv("SHOP_VERBOSE")
}

// Render is one line per item plus the total.
func Render(c cart.Cart) string {
	var b strings.Builder
	for _, it := range c.Items {
		fmt.Fprintf(&b, "%s x%d\n", it.Name, it.Quantity)
	}
	fmt.Fprintf(&b, "total %d\n", c.Total())
	return b.String()
}

// TaxLabel names the currency and tax rate.
func TaxLabel() string {
	return fmt.Sprintf("%s %d", price.Currency, price.TaxBasisPoints)
}
