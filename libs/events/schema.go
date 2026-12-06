package events

import (
	"bytes"
	_ "embed"
	"encoding/json"
	"fmt"
	"sync"

	"github.com/santhosh-tekuri/jsonschema/v5"
)

const envelopeSchemaURL = "https://seatflow.dev/schemas/envelope.v1.json"

//go:embed schema/envelope.v1.json
var envelopeSchemaJSON []byte

var (
	compileOnce    sync.Once
	envelopeSchema *jsonschema.Schema
	compileErr     error
)

func compiledSchema() (*jsonschema.Schema, error) {
	compileOnce.Do(func() {
		c := jsonschema.NewCompiler()
		c.Draft = jsonschema.Draft2020
		if err := c.AddResource(envelopeSchemaURL, bytes.NewReader(envelopeSchemaJSON)); err != nil {
			compileErr = err
			return
		}
		envelopeSchema, compileErr = c.Compile(envelopeSchemaURL)
	})
	return envelopeSchema, compileErr
}

// Validate checks raw JSON against the v1 envelope schema.
func Validate(raw []byte) error {
	sch, err := compiledSchema()
	if err != nil {
		return fmt.Errorf("compile envelope schema: %w", err)
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var doc any
	if err := dec.Decode(&doc); err != nil {
		return fmt.Errorf("invalid JSON: %w", err)
	}
	if err := sch.Validate(doc); err != nil {
		return fmt.Errorf("envelope invalid: %w", err)
	}
	return nil
}
