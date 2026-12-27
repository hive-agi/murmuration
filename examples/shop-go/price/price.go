// Package price computes item lines and tax for the shop.
package price

import "errors"

// TaxBasisPoints is the tax rate in basis points.
const TaxBasisPoints = 1100

// Currency names the money unit.
var Currency = "BRL"

type Item struct {
	Name     string
	Cents    int
	Quantity int
}

type Priced struct {
	Item  Item
	Cents int
}

// Discount is anything that takes cents off a line.
type Discount interface {
	Off(cents int) int
}

var ErrNegative = errors.New("negative price")

func init() {
	if TaxBasisPoints < 0 {
		panic("negative tax")
	}
}

// LineTotal is the untaxed total of an item.
func LineTotal(it Item) (int, error) {
	if it.Cents < 0 {
		return 0, ErrNegative
	}
	return it.Cents * it.Quantity, nil
}

// WithTax a lines cents with the tax rate, rounded down.
func WithTax(cents int) int {
	return cents + (cents*TaxBasisPoints)/10000
}

// TenPercentOff takes a tenth off.
type TenPercentOff struct{}

// Off implements Discount.
func (TenPercentOff) Off(cents int) int { return cents - cents/10 }

// FlatOff takes a fixed number of cents off.
type FlatOff struct{ Cents int }

// Off implements Discount.
func (f FlatOff) Off(cents int) int { return cents - f.Cents }
