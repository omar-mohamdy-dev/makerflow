INSERT INTO equipment (name,kind,details) VALUES
 ('Prusa MK4 · 01','FDM printer','Filament 3D printing'), ('Prusa MK4 · 02','FDM printer','Filament 3D printing'),
 ('Formlabs Form 4 · 01','Resin printer','High-detail resin 3D printing'), ('Epilog Fusion · 01','Laser cutter','Laser cutting and engraving')
ON CONFLICT (name) DO NOTHING;
