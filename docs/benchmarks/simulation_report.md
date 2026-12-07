# Unbox Real-Time Environment Simulation & Proof Report

Generated on **Windows 11** (Java 21.0.12.1) via `scripts/run-simulation.ps1`.

| Scenario | Time | Network Read | Traditional Peak Disk (2x) | Unbox Peak Disk | Space Reduction | Proof / Verification |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| 1. 100 Mbps Stream (80 MB ZIP) | 6985 ms | 80.00 MB | 160.00 MB | 80.00 MB | **50.0%** | 0 B archive stored; CRC32 verified=true |
| 2. Dropout & Chunk Resume (48 MB) | 4329 ms | 32.00 MB | 96.00 MB | 48.00 MB | **50.0%** | Part existed=true; Run2 fetched only 32.00 MB of 48 MB; CRC=true |
| 3. Selective Remote (10% of 100 MB) | 152 ms | 10.00 MB | 200.00 MB | 10.00 MB | **95.0%** | Preview=1.13 KB (10 entries); Saved 90% network |
| 4. Local ZIP Reverse Truncate (100 MB) | 94 ms | 0 B | 200.00 MB | 110.00 MB | **45.0%** | Strategy=REVERSE_TRUNCATE; Freed=100.00 MB; SourceDeleted=true |
| 5. Local TAR.GZ Hole-Punch (80 MB) | 123 ms | 0 B | 160.02 MB | 84.56 MB | **47.2%** | SparseCapable=true; MidStreamFreed=80.02 MB; Strategy=NTFS_SPARSE_HOLE_PUNCH; Deleted=true |
| 6. Split ZIP.001-.005 Cleanup (50 MB) | 48 ms | 0 B | 100.00 MB | 67.50 MB | **32.5%** | AllPartsDeleted=true; Freed=50.00 MB |
