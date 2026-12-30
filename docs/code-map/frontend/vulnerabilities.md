# Code map: frontend vulnerabilities

- frontend/src/features/vulnerabilities/{api.ts,index.ts}: report (polls while a scan runs), Scan now and badge summary hooks over `/hosts/:id/vulnerabilities`, types
- frontend/src/features/vulnerabilities/{SeverityBadge.tsx,SeverityBadge.css,SeverityBadge.test.tsx}: worst-severity badge linking to the page; neutral 'scan failed'
- frontend/src/features/vulnerabilities/{VulnerabilitiesPage.tsx,VulnerabilitiesPage.css,VulnerabilitiesPage.test.tsx}: `/environments/:id/vulnerabilities` containers, CVEs, fix advice, Scan now, running/finished status, deep links, enable
