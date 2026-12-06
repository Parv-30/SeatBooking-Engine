package layout

import "fmt"

// GenerateSeatIDs returns n seat ids in rows of perRow: A1..A20, B1..B20, ...,
// Z1.., AA1.. (spreadsheet-style row letters).
func GenerateSeatIDs(n, perRow int) []string {
	if perRow <= 0 {
		perRow = 20
	}
	out := make([]string, 0, n)
	for i := 0; i < n; i++ {
		out = append(out, fmt.Sprintf("%s%d", rowLabel(i/perRow), i%perRow+1))
	}
	return out
}

func rowLabel(r int) string {
	s := ""
	for r++; r > 0; r = (r - 1) / 26 {
		s = string(rune('A'+(r-1)%26)) + s
	}
	return s
}
