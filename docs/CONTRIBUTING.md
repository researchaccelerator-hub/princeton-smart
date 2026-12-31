
# Contribution Guide

Thank you for your interest in contributing to our academic open-source project! We value contributions from researchers, developers, students, and anyone who is enthusiastic about advancing knowledge and sharing ideas. This guide outlines how you can contribute effectively.

---

## **Table of Contents**
1. [Code of Conduct](#code-of-conduct)
2. [How to Contribute](#how-to-contribute)
3. [Setting Up the Development Environment](#setting-up-the-development-environment)
4. [Types of Contributions](#types-of-contributions)
5. [Submitting Contributions](#submitting-contributions)
6. [Citation and Acknowledgment](#citation-and-acknowledgment)
7. [Contact Information](#contact-information)

---

## **Code of Conduct**
By contributing to this project, you agree to adhere to our [Code of Conduct](CODE_OF_CONDUCT.md). We are committed to fostering an open, respectful, and inclusive community.

---

## **How to Contribute**

### **1. Report Issues**
- Found a bug? Please check if it has already been reported in the [Issues](https://github.com/example/repo/issues) section.
- If not, open a new issue. Provide a clear title and description, and include any relevant details (e.g., code snippets, logs, screenshots).

### **2. Suggest Enhancements**
- Have an idea to improve the project? Open an issue with the "enhancement" label.
- Include a description of the problem and your proposed solution.

### **3. Contribute Code**
- Before starting any work, check the open issues and assigned tasks to avoid duplicate efforts.
- If you're unsure about how to implement a feature, feel free to discuss it in an issue or [discussion forum](https://github.com/example/repo/discussions).

### **4. Documentation**
- Help us improve our documentation by clarifying instructions, adding examples, or fixing errors.

### **5. Share Use Cases**
- If you've used the project in your research or work, share your experience in the [Discussions](https://github.com/example/repo/discussions).

---

## **Setting Up the Development Environment**

1. **Clone the Repository:**
   ```bash
   git clone https://github.com/example/repo.git
   cd repo
   ```

2. **Install Dependencies:**
   Follow the instructions in the `README.md` to install the necessary dependencies.

3. **Run Tests:**
   Ensure the project works correctly on your system:
   ```bash
   ./run_tests.sh
   ```

4. **Create a Branch:**
   For new features or bug fixes, create a new branch:
   ```bash
   git checkout -b feature/your-feature-name
   ```

5. **Code Standards:**
   - Kotlin formatting follows ktlint with the Android Studio style, configured in `.editorconfig`. Run `./gradlew ktlintCheck` before opening a PR, and `./gradlew ktlintFormat` to fix what it reports.
   - Run Android Lint with `./gradlew lintDebug`. Issues that existed when these checks were added are recorded in `app/lint-baseline.xml` and `config/ktlint/baseline.xml`, so only new issues are reported. Do not add to the baselines; fix new issues instead.
   - Coroutines: take dispatchers by injection (`@IoDispatcher`, `@DefaultDispatcher`, `@MainDispatcher` from `di/DispatchersModule.kt`) instead of writing `Dispatchers.IO` inline. Launch from `lifecycleScope`, `viewModelScope`, a service's own scope, or the injected `@ApplicationScope` scope for work that must outlive a screen. For a fire-and-forget log row, call `LogRepository.saveLogInBackground` (`data/repository/LogRepository.kt`). Do not add `GlobalScope` or ad hoc `CoroutineScope(...)` launches.
   - Results: when a call can fail in ways the caller must handle differently (retry later, ask the participant to sign in, give up), return a type that names each outcome: an `enum` when outcomes carry no data, a `sealed interface` when they do. Examples are `UploadResult` (upload) and `SignInOutcome` (silent sign-in). Handle it with an exhaustive `when` and no `else`, so adding an outcome breaks the build at every caller. Do not return `Boolean` or `null` for such a failure, because it loses the reason (an offline phone looks like a wrong password). Exceptions may carry failures inside a class, as `S3UploadGateway` does for S3, but convert them to the result type before they cross its public API. A plain yes/no question can stay a `Boolean`.
   - Use descriptive commit messages and reference related issues (e.g., `Fixes #123`).

---

## **Types of Contributions**

### **1. Bug Fixes**
- Locate the issue in the codebase.
- Write a fix and include a test case that verifies the issue is resolved.

### **2. New Features**
- Propose your idea in an issue first.
- Ensure the feature aligns with the goals of the project.
- Add documentation and tests for your feature.

### **3. Academic Use Cases**
- If the project is used in a paper, dataset, or experiment, add your use case to the `SHOWCASE.md` or relevant documentation.

### **4. Testing**
- Write unit tests, integration tests, or stress tests.
- Use the existing test framework and add tests to the appropriate directory: JUnit 4, MockK for mocks, `kotlinx-coroutines-test` for coroutines, Turbine for `Flow` and `StateFlow`, and Robolectric where a test needs Android classes. Unit tests go in `app/src/test`, instrumented tests in `app/src/androidTest`. Do not add Mockito or JUnit 5 (Jupiter).

### **5. Documentation**
- Update or add documentation to the `docs/` folder or directly in the `README.md`.

---

## **Submitting Contributions**

### **1. Create a Pull Request (PR)**
- Once your work is ready, push it to your branch:
  ```bash
  git push origin feature/your-feature-name
  ```
- Open a pull request on GitHub and provide a detailed description of your changes.

### **2. PR Requirements**
- Pass all automated tests.
- Include documentation for new features or changes.
- Include references to related issues (e.g., "Fixes #123").
- Respond to feedback from maintainers.

---

## **Citation and Acknowledgment**

If this project is used in your research, please cite it using the following format:

```text
@misc{project_name,
  author = {Author Name(s)},
  title = {Project Title},
  year = {Year},
  publisher = {GitHub},
  journal = {GitHub repository},
  howpublished = {\url{https://github.com/example/repo}}
}
```

Add your published paper to the [Showcase](SHOWCASE.md) section to help others learn from your work!

---

## **Contact Information**
If you have questions or need support:
- Open an issue with the "question" label.
- Email the temporary maintainers at `info@screenlake`.

---

We’re excited to see your contributions and appreciate your effort in improving this project!
