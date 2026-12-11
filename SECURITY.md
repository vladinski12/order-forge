# Security Policy

OrderForge is a portfolio project built in the open. It is not hosted, has no production deployment and processes no real payments or customer data. Security is still part of the design (see the security pipeline in the [README](README.md) and `docs/threat-model.md` once it lands), so reports are welcome.

## Supported versions

Only the `main` branch is supported. There are no releases yet.

## Reporting a vulnerability

Please report vulnerabilities privately through GitHub: open the **Security** tab of this repository and choose **Report a vulnerability**. Do not open a public issue or pull request for a security problem.

Include what you can of:

- the affected service (`gateway`, `orders`, `ledger`), file or configuration
- steps to reproduce, or a proof of concept
- the impact you expect (e.g. auth bypass, duplicate ledger entries, secret exposure)

This is a one-person project, so responses are best effort. I aim to acknowledge reports within 7 days and will credit reporters in the fix unless you prefer otherwise.

## In scope

- Code and configuration in this repository: services, Kubernetes manifests, Terraform, CI workflows
- Weaknesses that break the guarantees in [`docs/SPECS.md`](docs/SPECS.md), such as a ledger entry being written twice, an unbalanced transaction being committed, or an event being lost between commit and publish
- Secrets committed to the repository

## Out of scope

- Findings that only apply to LocalStack's emulation of AWS rather than to the Terraform as written for real AWS
- Vulnerabilities in third-party dependencies with no demonstrated impact on this project (report those upstream)
- Denial of service against a local development cluster
