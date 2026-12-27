// Package cart holds shop lines and totals them.
package cart

import "shop-go/price"

type Cart struct {
	Items []price.Item
}

// Total is the taxed total of every line.
func (c Cart) Total() int {
	n := 0
	for _, it := range c.Items {
		line, err := price.LineTotal(it)
		if err != nil {
			continue
		}
		n += line
	}
	return price.WithTax(n)
}
