CREATE TABLE IF NOT EXISTS system_meta (
                meta_key TEXT PRIMARY KEY,
                meta_value TEXT NOT NULL
            );
CREATE TABLE IF NOT EXISTS shifts (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                is_default_unassigned INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
CREATE TABLE IF NOT EXISTS statuses (
                id TEXT PRIMARY KEY,
                code_key TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL UNIQUE,
                symbol TEXT NOT NULL UNIQUE,
                color_hex TEXT NOT NULL,
                text_color_hex TEXT NOT NULL DEFAULT '#FFFFFF',
                is_system INTEGER NOT NULL DEFAULT 0,
                is_smart_pending INTEGER NOT NULL DEFAULT 0,
                is_archived INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 100,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
CREATE TABLE IF NOT EXISTS status_definition_history (
                id TEXT PRIMARY KEY,
                status_id TEXT NOT NULL,
                effective_date TEXT NOT NULL,
                name TEXT NOT NULL,
                symbol TEXT NOT NULL,
                color_hex TEXT NOT NULL,
                created_at TEXT NOT NULL,
                FOREIGN KEY (status_id) REFERENCES statuses(id)
            );
CREATE TABLE IF NOT EXISTS employees (
                id TEXT PRIMARY KEY,
                employee_code TEXT NOT NULL UNIQUE,
                rank TEXT NOT NULL,
                full_name TEXT NOT NULL,
                shift_id TEXT NOT NULL,
                joined_date TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                removed_date TEXT,
                imported_unknown_shift_name TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                FOREIGN KEY (shift_id) REFERENCES shifts(id)
            );
CREATE TABLE IF NOT EXISTS employee_code_registry (
                employee_code TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                registered_at TEXT NOT NULL,
                FOREIGN KEY (employee_id) REFERENCES employees(id)
            );
CREATE TABLE IF NOT EXISTS employee_history (
                id TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                effective_date TEXT NOT NULL,
                employee_code TEXT NOT NULL,
                full_name TEXT NOT NULL,
                rank TEXT NOT NULL,
                shift_id TEXT NOT NULL,
                changed_by_user_id TEXT,
                changed_by_name TEXT NOT NULL,
                created_at TEXT NOT NULL,
                FOREIGN KEY (employee_id) REFERENCES employees(id),
                FOREIGN KEY (shift_id) REFERENCES shifts(id)
            );
CREATE INDEX IF NOT EXISTS idx_emp_history_emp_date ON employee_history(employee_id, effective_date);
CREATE TABLE IF NOT EXISTS users (
                id TEXT PRIMARY KEY,
                username TEXT NOT NULL UNIQUE COLLATE NOCASE,
                internal_email TEXT NOT NULL UNIQUE COLLATE NOCASE,
                password_hash TEXT NOT NULL,
                full_name TEXT NOT NULL,
                role TEXT NOT NULL,
                linked_employee_id TEXT,
                is_active INTEGER NOT NULL DEFAULT 1,
                is_protected_root INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                FOREIGN KEY (linked_employee_id) REFERENCES employees(id)
            );
CREATE TABLE IF NOT EXISTS leave_permission_grants (
                id TEXT PRIMARY KEY,
                grant_type TEXT NOT NULL,
                scope_type TEXT NOT NULL,
                source_shift_id TEXT,
                source_shift_name_snapshot TEXT,
                start_date TEXT NOT NULL,
                end_date TEXT NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                created_by_user_id TEXT,
                created_at TEXT NOT NULL
            );
CREATE TABLE IF NOT EXISTS leave_permission_members (
                grant_id TEXT NOT NULL,
                employee_id TEXT NOT NULL,
                PRIMARY KEY (grant_id, employee_id),
                FOREIGN KEY (grant_id) REFERENCES leave_permission_grants(id) ON DELETE CASCADE,
                FOREIGN KEY (employee_id) REFERENCES employees(id)
            );
CREATE TABLE IF NOT EXISTS daily_attendance (
                id TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                attendance_date TEXT NOT NULL,
                status_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                grant_id TEXT,
                pending_origin_type TEXT,
                reason TEXT,
                approved_by_user_id TEXT,
                approved_by_name TEXT,
                approved_at TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                UNIQUE(employee_id, attendance_date),
                FOREIGN KEY (employee_id) REFERENCES employees(id),
                FOREIGN KEY (status_id) REFERENCES statuses(id),
                FOREIGN KEY (grant_id) REFERENCES leave_permission_grants(id)
            );
CREATE INDEX IF NOT EXISTS idx_daily_date ON daily_attendance(attendance_date);
CREATE INDEX IF NOT EXISTS idx_daily_emp_date ON daily_attendance(employee_id, attendance_date);
CREATE TABLE IF NOT EXISTS audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                action_name TEXT NOT NULL,
                actor_user_id TEXT,
                actor_name TEXT NOT NULL,
                target_display TEXT NOT NULL,
                created_at TEXT NOT NULL,
                before_details TEXT NOT NULL DEFAULT '',
                after_details TEXT NOT NULL DEFAULT ''
            );
CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_logs(created_at);
