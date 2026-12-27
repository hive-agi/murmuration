// Command shop prints a cart report.
package main

import (
	"fmt"

	"shop-go/cart"
	"shop-go/price"
	"shop-go/report"
)

func main() {
	c := cart.Cart{Items: []price.Item{{Name: "tea", Cents: 100, Quantity: 2}}}
	fmt.Print(report.Render(c))
}
