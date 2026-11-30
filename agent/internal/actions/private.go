package actions

// PrivateJSON reuses the existing bounded atomic storage and cross-process lock
// for additive control state. Names are internal constants, never API input.
func (s Store) PrivateJSON(name string, value any, change func() error) error {
	switch name {
	case "controls-permissions.json", "controls-operations.json":
	default:
		return ErrRegistry
	}
	return s.locked(func() error {
		if err := s.read(name, value, true); err != nil {
			return err
		}
		if change == nil {
			return nil
		}
		if err := change(); err != nil {
			return err
		}
		return s.write(name, value)
	})
}
